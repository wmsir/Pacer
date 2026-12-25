package com.wmdb.service;

import com.alibaba.druid.DbType;
import com.alibaba.druid.sql.SQLUtils;
import com.alibaba.druid.sql.ast.SQLExpr;
import com.alibaba.druid.sql.ast.SQLName;
import com.alibaba.druid.sql.ast.SQLObject;
import com.alibaba.druid.sql.ast.SQLOrderBy;
import com.alibaba.druid.sql.ast.SQLOver;
import com.alibaba.druid.sql.ast.SQLStatement;
import com.alibaba.druid.sql.ast.expr.SQLAllColumnExpr;
import com.alibaba.druid.sql.ast.expr.SQLBetweenExpr;
import com.alibaba.druid.sql.ast.expr.SQLBinaryOpExpr;
import com.alibaba.druid.sql.ast.expr.SQLBinaryOperator;
import com.alibaba.druid.sql.ast.expr.SQLCaseExpr;
import com.alibaba.druid.sql.ast.expr.SQLCastExpr;
import com.alibaba.druid.sql.ast.expr.SQLIdentifierExpr;
import com.alibaba.druid.sql.ast.expr.SQLInListExpr;
import com.alibaba.druid.sql.ast.expr.SQLInSubQueryExpr;
import com.alibaba.druid.sql.ast.expr.SQLMethodInvokeExpr;
import com.alibaba.druid.sql.ast.expr.SQLPropertyExpr;
import com.alibaba.druid.sql.ast.expr.SQLQueryExpr;
import com.alibaba.druid.sql.ast.statement.SQLExprTableSource;
import com.alibaba.druid.sql.ast.statement.SQLJoinTableSource;
import com.alibaba.druid.sql.ast.statement.SQLSelect;
import com.alibaba.druid.sql.ast.statement.SQLSelectGroupByClause;
import com.alibaba.druid.sql.ast.statement.SQLSelectItem;
import com.alibaba.druid.sql.ast.statement.SQLSelectOrderByItem;
import com.alibaba.druid.sql.ast.statement.SQLSelectQuery;
import com.alibaba.druid.sql.ast.statement.SQLSelectQueryBlock;
import com.alibaba.druid.sql.ast.statement.SQLSelectStatement;
import com.alibaba.druid.sql.ast.statement.SQLSubqueryTableSource;
import com.alibaba.druid.sql.ast.statement.SQLTableSource;
import com.alibaba.druid.sql.ast.statement.SQLUnionQuery;
import com.alibaba.druid.sql.ast.statement.SQLUnionQueryTableSource;
import com.alibaba.druid.sql.ast.statement.SQLWithSubqueryClause;
import com.alibaba.druid.sql.visitor.SQLASTVisitorAdapter;
import com.wmdb.model.DataMaskingRule;
import lombok.extern.slf4j.Slf4j;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 基于 Druid SQL AST 血缘追踪 + JDBC ResultSetMetaData 物理来源 + Fail-Closed 兜底的防绕过脱敏解析器。
 * <p>
 * 彻底阻断以下常见脱敏绕过手段：
 * 1. 列别名绕过：SELECT phone AS p FROM users；
 * 2. 函数/表达式变形绕过：CONCAT / SUBSTR / REVERSE / HEX / TO_BASE64 / COALESCE / CASE WHEN 等（一律升级为全掩码）；
 * 3. 子查询 / 派生表 / CTE / UNION / 标量子查询绕过；
 * 4. 跨库限定表名绕过：SELECT other_db.users.phone FROM other_db.users；
 * 5. 无法安全判定来源列但查询涉及敏感表时，默认 fail-closed 全掩码。
 * </p>
 */
@Slf4j
public final class SqlMaskingResolver {

    /**
     * 高敏列精确 IN (...) 单次允许枚举的元素上限，防止单条 SQL 塞入大规模字典批量撞库。
     */
    public static final int MAX_SENSITIVE_IN_LIST_ITEMS = 20;

    private SqlMaskingResolver() {
    }

    /**
     * JDBC ResultSetMetaData 提取的单列物理与标签元信息
     */
    public record ResultColumnMeta(String label, String columnName, String tableName, String schemaName) {
    }

    /**
     * 最终解析出的单列脱敏动作
     */
    public record ResolvedMask(DataMaskingRule rule, boolean forceFullMask, String displayRuleName) {
        public static ResolvedMask direct(DataMaskingRule rule, String displayName) {
            return new ResolvedMask(rule, false, displayName);
        }

        public static ResolvedMask fullMask(DataMaskingRule sourceRule, String displayName) {
            return new ResolvedMask(sourceRule, true, displayName);
        }
    }

    /**
     * P1: 敏感列侧信道猜解违规记录（WHERE/HAVING/JOIN ON/ORDER BY/CASE/除零盲注）
     */
    public record SideChannelViolation(String clause, String column, String reason) {
    }

    private static final Set<String> SAFE_HASH_INDEX_FUNCTIONS = Set.of(
            "md5", "sha", "sha1", "sha2", "sha256", "sha512", "sm3", "unhex"
    );

    /**
     * P1: 基于 Druid AST 检查敏感脱敏列是否被用于侧信道猜解谓词或排序。
     * <p>
     * 放行场景：对敏感列的精确等值查询（{@code =} / {@code <=>}）、精确哈希匹配（{@code MD5(phone) = '...'}）、
     * 集合精确匹配（{@code IN (...)}）与空值判断（{@code IS NULL / IS NOT NULL}）。
     * 拦截场景：{@code LIKE / RLIKE / REGEXP} 模糊前缀猜解、{@code > / >= / < / <= / BETWEEN} 二分范围猜解、
     * {@code ORDER BY} 明文排序泄露、函数拆解（{@code SUBSTR/LEFT/ASCII/LENGTH/CAST} 等）以及算术/除零错误盲注。
     * </p>
     */
    public static List<SideChannelViolation> detectSensitiveSideChannelViolations(
            String sql,
            String dbType,
            String currentDb,
            List<DataMaskingRule> activeRules) {
        if (sql == null || sql.isBlank() || activeRules == null || activeRules.isEmpty()) {
            return Collections.emptyList();
        }
        RuleIndex ruleIndex = new RuleIndex(currentDb, activeRules);
        if (ruleIndex.isEmpty()) {
            return Collections.emptyList();
        }
        String clean = SqlQueryService.stripLeadingComments(sql.trim());
        DbType druidType = SqlQueryService.resolveDruidDbType(dbType);
        List<SQLStatement> statements;
        try {
            statements = SQLUtils.parseStatements(clean, druidType);
        } catch (Exception e) {
            return Collections.emptyList();
        }
        if (statements == null || statements.size() != 1) {
            return Collections.emptyList();
        }
        SQLStatement stmt = statements.get(0);
        if (!(stmt instanceof SQLSelectStatement selectStmt) || selectStmt.getSelect() == null) {
            return Collections.emptyList();
        }
        List<SideChannelViolation> violations = new ArrayList<>();
        inspectSelectSideChannels(selectStmt.getSelect(), Collections.emptyMap(), null, ruleIndex, violations);
        return violations;
    }

    private static void inspectSelectSideChannels(SQLSelect select,
                                                  Map<String, DerivedSchema> outerCtes,
                                                  FromContext outerFrom,
                                                  RuleIndex ruleIndex,
                                                  List<SideChannelViolation> violations) {
        if (select == null || select.getQuery() == null) {
            return;
        }
        Map<String, DerivedSchema> ctes = new HashMap<>(outerCtes);
        SQLWithSubqueryClause withClause = select.getWithSubQuery();
        if (withClause != null && withClause.getEntries() != null) {
            for (SQLWithSubqueryClause.Entry entry : withClause.getEntries()) {
                String cteName = normalizeId(entry.getAlias());
                if (entry.getSubQuery() != null) {
                    inspectSelectSideChannels(entry.getSubQuery(), ctes, outerFrom, ruleIndex, violations);
                    DerivedSchema cteSchema = analyzeSelect(entry.getSubQuery(), ctes, outerFrom, ruleIndex);
                    if (entry.getColumns() != null && !entry.getColumns().isEmpty()) {
                        cteSchema = cteSchema.renameColumns(entry.getColumns());
                    }
                    if (!cteName.isEmpty()) {
                        ctes.put(cteName, cteSchema);
                    }
                }
            }
        }
        inspectQuerySideChannels(select.getQuery(), ctes, outerFrom, ruleIndex, violations);
        if (select.getOrderBy() != null) {
            DerivedSchema schema = analyzeQuery(select.getQuery(), ctes, outerFrom, ruleIndex);
            FromContext orderCtx = new FromContext(outerFrom, ruleIndex);
            orderCtx.addDerived("", schema);
            inspectOrderBySideChannels(select.getOrderBy(), ctes, orderCtx, ruleIndex, violations);
        }
    }

    private static void inspectQuerySideChannels(SQLSelectQuery query,
                                                 Map<String, DerivedSchema> ctes,
                                                 FromContext outerFrom,
                                                 RuleIndex ruleIndex,
                                                 List<SideChannelViolation> violations) {
        if (query instanceof SQLUnionQuery union) {
            inspectQuerySideChannels(union.getLeft(), ctes, outerFrom, ruleIndex, violations);
            inspectQuerySideChannels(union.getRight(), ctes, outerFrom, ruleIndex, violations);
            if (union.getOrderBy() != null) {
                DerivedSchema schema = analyzeQuery(union, ctes, outerFrom, ruleIndex);
                FromContext orderCtx = new FromContext(outerFrom, ruleIndex);
                orderCtx.addDerived("", schema);
                inspectOrderBySideChannels(union.getOrderBy(), ctes, orderCtx, ruleIndex, violations);
            }
            return;
        }
        if (!(query instanceof SQLSelectQueryBlock qb)) {
            return;
        }
        FromContext from = new FromContext(outerFrom, ruleIndex);
        collectTableSources(qb.getFrom(), ctes, from, ruleIndex);
        inspectTableSourceSideChannels(qb.getFrom(), ctes, from, ruleIndex, violations);

        if (qb.getWhere() != null) {
            inspectPredicateExpr(qb.getWhere(), "WHERE", ctes, from, ruleIndex, violations);
        }
        SQLSelectGroupByClause groupBy = qb.getGroupBy();
        if (groupBy != null) {
            if (groupBy.getItems() != null) {
                for (SQLExpr groupItem : groupBy.getItems()) {
                    if (groupItem == null) continue;
                    String sensitiveCol = findFirstSensitiveColumn(groupItem, ctes, from, ruleIndex);
                    if (sensitiveCol != null) {
                        violations.add(new SideChannelViolation(
                                "GROUP BY", sensitiveCol, "禁止按脱敏敏感列分组以防通过频次与分布侧信道推断明文"));
                    }
                }
            }
            if (groupBy.getHaving() != null) {
                inspectPredicateExpr(groupBy.getHaving(), "HAVING", ctes, from, ruleIndex, violations);
            }
        }
        if (qb.getOrderBy() != null) {
            inspectOrderBySideChannels(qb.getOrderBy(), ctes, from, ruleIndex, violations);
        }
        // SELECT 列表中的除零/条件分支盲注（例如 SELECT 1 / CASE WHEN phone LIKE '138%' THEN 0 ELSE 1 END）
        for (SQLSelectItem item : qb.getSelectList()) {
            if (item != null && item.getExpr() != null) {
                inspectSelectErrorChannel(item.getExpr(), ctes, from, ruleIndex, violations);
            }
        }
    }

    private static void inspectTableSourceSideChannels(SQLTableSource source,
                                                       Map<String, DerivedSchema> ctes,
                                                       FromContext currentFrom,
                                                       RuleIndex ruleIndex,
                                                       List<SideChannelViolation> violations) {
        if (source == null) {
            return;
        }
        if (source instanceof SQLJoinTableSource join) {
            inspectTableSourceSideChannels(join.getLeft(), ctes, currentFrom, ruleIndex, violations);
            inspectTableSourceSideChannels(join.getRight(), ctes, currentFrom, ruleIndex, violations);
            if (join.getCondition() != null) {
                inspectPredicateExpr(join.getCondition(), "JOIN ON", ctes, currentFrom, ruleIndex, violations);
            }
        } else if (source instanceof SQLSubqueryTableSource sub && sub.getSelect() != null) {
            inspectSelectSideChannels(sub.getSelect(), ctes, currentFrom.outerFrom, ruleIndex, violations);
        } else if (source instanceof SQLUnionQueryTableSource unionTs && unionTs.getUnion() != null) {
            inspectQuerySideChannels(unionTs.getUnion(), ctes, currentFrom.outerFrom, ruleIndex, violations);
        }
    }

    private static void inspectOrderBySideChannels(SQLOrderBy orderBy,
                                                   Map<String, DerivedSchema> ctes,
                                                   FromContext from,
                                                   RuleIndex ruleIndex,
                                                   List<SideChannelViolation> violations) {
        if (orderBy == null || orderBy.getItems() == null) {
            return;
        }
        for (SQLSelectOrderByItem item : orderBy.getItems()) {
            if (item == null || item.getExpr() == null) continue;
            String sensitiveCol = findFirstSensitiveColumn(item.getExpr(), ctes, from, ruleIndex);
            if (sensitiveCol != null) {
                violations.add(new SideChannelViolation("ORDER BY", sensitiveCol, "禁止对脱敏敏感列排序以防明文顺序泄露"));
            }
        }
    }

    private static void inspectSelectErrorChannel(SQLExpr expr,
                                                  Map<String, DerivedSchema> ctes,
                                                  FromContext from,
                                                  RuleIndex ruleIndex,
                                                  List<SideChannelViolation> violations) {
        expr.accept(new SQLASTVisitorAdapter() {
            @Override
            public boolean visit(SQLQueryExpr q) {
                inspectSelectSideChannels(q.getSubQuery(), ctes, from, ruleIndex, violations);
                return false;
            }

            @Override
            public boolean visit(SQLCaseExpr caseExpr) {
                if (caseExpr.getItems() != null) {
                    for (SQLCaseExpr.Item it : caseExpr.getItems()) {
                        if (it != null && it.getConditionExpr() != null) {
                            inspectPredicateExpr(it.getConditionExpr(), "CASE WHEN", ctes, from, ruleIndex, violations);
                        }
                    }
                }
                return true;
            }

            @Override
            public boolean visit(SQLOver over) {
                if (over.getPartitionBy() != null) {
                    for (SQLExpr partExpr : over.getPartitionBy()) {
                        if (partExpr == null) continue;
                        String col = findFirstSensitiveColumn(partExpr, ctes, from, ruleIndex);
                        if (col != null) {
                            violations.add(new SideChannelViolation(
                                    "OVER PARTITION BY", col, "禁止在窗口函数 PARTITION BY 中引用脱敏敏感列以防分组侧信道泄露"));
                        }
                    }
                }
                if (over.getOrderBy() != null) {
                    inspectOrderBySideChannels(over.getOrderBy(), ctes, from, ruleIndex, violations);
                }
                return true;
            }

            @Override
            public boolean visit(SQLBinaryOpExpr bin) {
                SQLBinaryOperator op = bin.getOperator();
                if (op == SQLBinaryOperator.Divide || op == SQLBinaryOperator.Modulus) {
                    String col = findFirstSensitiveColumn(bin.getRight(), ctes, from, ruleIndex);
                    if (col == null) {
                        col = findFirstSensitiveColumn(bin.getLeft(), ctes, from, ruleIndex);
                    }
                    if (col != null) {
                        violations.add(new SideChannelViolation("SELECT", col, "禁止将敏感列用于除/模运算以防除零报错盲注"));
                    }
                }
                return true;
            }
        });
    }

    private static void inspectPredicateExpr(SQLExpr expr,
                                             String clause,
                                             Map<String, DerivedSchema> ctes,
                                             FromContext from,
                                             RuleIndex ruleIndex,
                                             List<SideChannelViolation> violations) {
        if (expr == null) {
            return;
        }
        expr.accept(new SQLASTVisitorAdapter() {
            @Override
            public boolean visit(SQLQueryExpr q) {
                inspectSelectSideChannels(q.getSubQuery(), ctes, from, ruleIndex, violations);
                return false;
            }

            @Override
            public boolean visit(SQLInSubQueryExpr inSub) {
                if (inSub.getSubQuery() != null) {
                    inspectSelectSideChannels(inSub.getSubQuery(), ctes, from, ruleIndex, violations);
                }
                if (inSub.getExpr() != null && !isDirectOrSafeHashColumnRef(inSub.getExpr())) {
                    String col = findFirstSensitiveColumn(inSub.getExpr(), ctes, from, ruleIndex);
                    if (col != null) {
                        violations.add(new SideChannelViolation(clause, col, "禁止对敏感列做函数拆解后参与 IN 子查询"));
                    }
                }
                return false;
            }

            @Override
            public boolean visit(SQLInListExpr inList) {
                if (inList.getExpr() != null) {
                    String col = findFirstSensitiveColumn(inList.getExpr(), ctes, from, ruleIndex);
                    if (col != null) {
                        if (!isDirectOrSafeHashColumnRef(inList.getExpr())) {
                            violations.add(new SideChannelViolation(clause, col, "禁止对敏感列做函数/表达式变换后参与 IN 检索"));
                        } else if (inList.getTargetList() != null
                                && inList.getTargetList().size() > MAX_SENSITIVE_IN_LIST_ITEMS) {
                            violations.add(new SideChannelViolation(
                                    clause,
                                    col,
                                    "脱敏敏感列 IN (...) 枚举项达到 " + inList.getTargetList().size()
                                            + " 项（安全上限 " + MAX_SENSITIVE_IN_LIST_ITEMS + " 项），禁止大规模字典撞库"));
                        }
                    }
                }
                return true;
            }

            @Override
            public boolean visit(SQLBetweenExpr between) {
                String col = findFirstSensitiveColumn(between.getTestExpr(), ctes, from, ruleIndex);
                if (col == null) col = findFirstSensitiveColumn(between.getBeginExpr(), ctes, from, ruleIndex);
                if (col == null) col = findFirstSensitiveColumn(between.getEndExpr(), ctes, from, ruleIndex);
                if (col != null) {
                    violations.add(new SideChannelViolation(clause, col, "禁止对脱敏敏感列执行 BETWEEN 区间范围猜解"));
                }
                return false;
            }

            @Override
            public boolean visit(SQLCaseExpr caseExpr) {
                String col = findFirstSensitiveColumn(caseExpr, ctes, from, ruleIndex);
                if (col != null) {
                    violations.add(new SideChannelViolation(clause, col, "禁止在谓词 CASE WHEN 中基于敏感列构造条件分支猜解"));
                }
                return false;
            }

            @Override
            public boolean visit(SQLOver over) {
                if (over.getPartitionBy() != null) {
                    for (SQLExpr partExpr : over.getPartitionBy()) {
                        if (partExpr == null) continue;
                        String col = findFirstSensitiveColumn(partExpr, ctes, from, ruleIndex);
                        if (col != null) {
                            violations.add(new SideChannelViolation(
                                    "OVER PARTITION BY", col, "禁止在窗口函数 PARTITION BY 中引用脱敏敏感列以防分组侧信道泄露"));
                        }
                    }
                }
                if (over.getOrderBy() != null) {
                    inspectOrderBySideChannels(over.getOrderBy(), ctes, from, ruleIndex, violations);
                }
                return true;
            }

            @Override
            public boolean visit(SQLBinaryOpExpr bin) {
                SQLBinaryOperator op = bin.getOperator();
                if (op == null) return true;

                // 逻辑连接符继续深入左右子树
                if (op == SQLBinaryOperator.BooleanAnd
                        || op == SQLBinaryOperator.BooleanOr
                        || op == SQLBinaryOperator.BooleanXor) {
                    return true;
                }

                // 1. 模糊匹配 / 正则匹配（兼容各版本 Druid 正则枚举）
                String opName = op.name();
                if (op == SQLBinaryOperator.Like
                        || op == SQLBinaryOperator.NotLike
                        || op == SQLBinaryOperator.RLike
                        || op == SQLBinaryOperator.NotRLike
                        || op == SQLBinaryOperator.ILike
                        || op == SQLBinaryOperator.NotILike
                        || op == SQLBinaryOperator.RegExp
                        || op == SQLBinaryOperator.NotRegExp
                        || opName.contains("POSIX_Regular")
                        || opName.contains("SimilarTo")) {
                    String col = findFirstSensitiveColumn(bin.getLeft(), ctes, from, ruleIndex);
                    if (col == null) col = findFirstSensitiveColumn(bin.getRight(), ctes, from, ruleIndex);
                    if (col != null) {
                        violations.add(new SideChannelViolation(clause, col, "禁止对脱敏敏感列执行 LIKE/正则模糊猜解"));
                    }
                    return false;
                }

                // 2. 大小范围比较（二分盲注）
                if (op == SQLBinaryOperator.LessThan
                        || op == SQLBinaryOperator.LessThanOrEqual
                        || op == SQLBinaryOperator.GreaterThan
                        || op == SQLBinaryOperator.GreaterThanOrEqual
                        || op == SQLBinaryOperator.LessThanOrGreater) {
                    String col = findFirstSensitiveColumn(bin.getLeft(), ctes, from, ruleIndex);
                    if (col == null) col = findFirstSensitiveColumn(bin.getRight(), ctes, from, ruleIndex);
                    if (col != null) {
                        violations.add(new SideChannelViolation(clause, col, "禁止对脱敏敏感列执行大小区间比较（防二分盲注）"));
                    }
                    return false;
                }

                // 3. 精确等值 / IS / IS NOT：仅放行直接列引用或安全哈希索引匹配，禁止 SUBSTR/LEFT/ASCII/CAST/算术变换
                if (op == SQLBinaryOperator.Equality
                        || op == SQLBinaryOperator.NotEqual
                        || op == SQLBinaryOperator.Is
                        || op == SQLBinaryOperator.IsNot) {
                    checkTransformedSensitiveOperand(bin.getLeft(), clause, ctes, from, ruleIndex, violations);
                    checkTransformedSensitiveOperand(bin.getRight(), clause, ctes, from, ruleIndex, violations);
                    return false;
                }

                // 4. 算术/位运算侧信道
                if (op.isArithmetic() || op == SQLBinaryOperator.BitwiseAnd || op == SQLBinaryOperator.BitwiseOr
                        || op == SQLBinaryOperator.BitwiseXor || op == SQLBinaryOperator.LeftShift || op == SQLBinaryOperator.RightShift) {
                    String col = findFirstSensitiveColumn(bin.getLeft(), ctes, from, ruleIndex);
                    if (col == null) col = findFirstSensitiveColumn(bin.getRight(), ctes, from, ruleIndex);
                    if (col != null) {
                        violations.add(new SideChannelViolation(clause, col, "禁止对脱敏敏感列执行算术/位运算侧信道探测"));
                    }
                    return false;
                }
                return true;
            }

            @Override
            public boolean visit(SQLMethodInvokeExpr method) {
                String fn = normalizeId(method.getMethodName());
                if (SAFE_HASH_INDEX_FUNCTIONS.contains(fn)) {
                    return false;
                }
                String col = findFirstSensitiveColumn(method, ctes, from, ruleIndex);
                if (col != null) {
                    violations.add(new SideChannelViolation(clause, col, "禁止在谓词中对脱敏敏感列调用函数 [" + method.getMethodName() + "] 进行拆解猜解"));
                }
                return false;
            }

            @Override
            public boolean visit(SQLCastExpr castExpr) {
                String col = findFirstSensitiveColumn(castExpr, ctes, from, ruleIndex);
                if (col != null) {
                    violations.add(new SideChannelViolation(clause, col, "禁止在谓词中对脱敏敏感列执行 CAST 类型转换探测"));
                }
                return false;
            }
        });
    }

    private static void checkTransformedSensitiveOperand(SQLExpr operand,
                                                         String clause,
                                                         Map<String, DerivedSchema> ctes,
                                                         FromContext from,
                                                         RuleIndex ruleIndex,
                                                         List<SideChannelViolation> violations) {
        if (operand == null || isDirectOrSafeHashColumnRef(operand)) {
            return;
        }
        String col = findFirstSensitiveColumn(operand, ctes, from, ruleIndex);
        if (col != null) {
            violations.add(new SideChannelViolation(clause, col, "禁止在等值条件中对脱敏敏感列使用函数、切片或表达式变形"));
        }
    }

    private static boolean isDirectOrSafeHashColumnRef(SQLExpr expr) {
        if (expr instanceof SQLIdentifierExpr || expr instanceof SQLPropertyExpr) {
            return true;
        }
        if (expr instanceof SQLMethodInvokeExpr m) {
            String fn = normalizeId(m.getMethodName());
            if (SAFE_HASH_INDEX_FUNCTIONS.contains(fn) && m.getArguments() != null && m.getArguments().size() <= 2) {
                SQLExpr arg0 = m.getArguments().isEmpty() ? null : m.getArguments().get(0);
                return arg0 instanceof SQLIdentifierExpr || arg0 instanceof SQLPropertyExpr;
            }
        }
        return false;
    }

    private static String findFirstSensitiveColumn(SQLExpr expr,
                                                   Map<String, DerivedSchema> ctes,
                                                   FromContext from,
                                                   RuleIndex ruleIndex) {
        if (expr == null) {
            return null;
        }
        final String[] found = {null};
        expr.accept(new SQLASTVisitorAdapter() {
            @Override
            public boolean visit(SQLQueryExpr queryExpr) {
                if (found[0] != null) return false;
                DerivedSchema subSchema = analyzeSelect(queryExpr.getSubQuery(), ctes, from, ruleIndex);
                if (subSchema.hasAnyMaskedColumn()) {
                    DataMaskingRule r = subSchema.firstMaskedRule();
                    found[0] = r != null ? r.getColumnName() : "subquery_sensitive_col";
                }
                return false;
            }

            @Override
            public boolean visit(SQLPropertyExpr prop) {
                if (found[0] != null) return false;
                String col = normalizeId(prop.getName());
                if ("*".equals(col)) return false;
                String owner = extractOwnerQualifier(prop.getOwner());
                ColumnTaint t = from.resolveColumn(owner, col);
                if (t.isMasked()) {
                    found[0] = col;
                }
                return false;
            }

            @Override
            public boolean visit(SQLIdentifierExpr id) {
                if (found[0] != null) return false;
                SQLObject parent = id.getParent();
                if (parent instanceof SQLPropertyExpr p && p.getOwner() == id) return false;
                if (parent instanceof SQLMethodInvokeExpr m && m.getOwner() == id) return false;
                String col = normalizeId(id.getName());
                if (col.isEmpty() || isSqlKeywordLiteral(col)) return false;
                ColumnTaint t = from.resolveColumn(null, col);
                if (t.isMasked()) {
                    found[0] = col;
                }
                return false;
            }
        });
        return found[0];
    }

    /**
     * 解析结果集中每一列（0-based 索引）需要执行的脱敏规则。
     */
    public static Map<Integer, ResolvedMask> resolveColumnMasks(String sql,
                                                                String dbType,
                                                                String currentDb,
                                                                List<DataMaskingRule> activeRules,
                                                                List<ResultColumnMeta> resultColumns) {
        if (activeRules == null || activeRules.isEmpty() || resultColumns == null || resultColumns.isEmpty()) {
            return Collections.emptyMap();
        }

        RuleIndex ruleIndex = new RuleIndex(currentDb, activeRules);
        if (ruleIndex.isEmpty()) {
            return Collections.emptyMap();
        }

        Map<Integer, ResolvedMask> resolved = new LinkedHashMap<>();

        // 1. 解析 AST，追踪每列在 SELECT / 子查询 / CTE / UNION / 表达式中的真实血缘
        AstAnalysisResult astResult = analyzeSql(sql, dbType, ruleIndex);

        int colCount = resultColumns.size();
        // AST 精确位置映射（无通配符且列数对齐，或通配符前后可按前缀/后缀对齐）
        ColumnTaint[] positionalTaints = mapTaintsToPositions(astResult.schema, colCount, resultColumns);

        for (int i = 0; i < colCount; i++) {
            ResultColumnMeta meta = resultColumns.get(i);
            ColumnTaint astTaint = positionalTaints[i];

            // 若 AST 解析失败（但语句看似 SELECT）且存在脱敏规则：fail-closed 默认全掩码
            if (astResult.parseFailed) {
                DataMaskingRule metaRule = matchByMetadata(ruleIndex, meta);
                if (metaRule != null) {
                    resolved.put(i, ResolvedMask.direct(metaRule, friendlyName(metaRule.getRuleType())));
                } else {
                    resolved.put(i, ResolvedMask.fullMask(null, "语法来源不可判定(默认全掩码)"));
                }
                continue;
            }

            // 跳过 SHOW / DESC 等非 SELECT 元数据命令（除非物理元数据命中）
            if (!astResult.isSelectStatement) {
                DataMaskingRule metaRule = matchByMetadata(ruleIndex, meta);
                if (metaRule != null) {
                    resolved.put(i, ResolvedMask.direct(metaRule, friendlyName(metaRule.getRuleType())));
                }
                continue;
            }

            // 优先级 1：AST 明确检测到表达式/函数包装敏感列或不确定来源 -> 强制全掩码（防 SUBSTR/HEX/CONCAT/REVERSE 泄露）
            if (astTaint != null && astTaint.forceFullMask) {
                String label = astTaint.reason != null ? astTaint.reason : "敏感列派生表达式(全掩码)";
                resolved.put(i, ResolvedMask.fullMask(astTaint.rule, label));
                continue;
            }

            // 优先级 2：AST 明确追踪到直接来源敏感列（含别名、子查询、CTE、UNION）
            if (astTaint != null && astTaint.rule != null) {
                resolved.put(i, ResolvedMask.direct(astTaint.rule, friendlyName(astTaint.rule.getRuleType())));
                continue;
            }

            // 优先级 3：JDBC 物理元数据匹配（处理 SELECT * / t.* 及驱动上报了真实表名与原始列名的情况）
            DataMaskingRule metaRule = matchByMetadata(ruleIndex, meta);
            if (metaRule != null) {
                resolved.put(i, ResolvedMask.direct(metaRule, friendlyName(metaRule.getRuleType())));
                continue;
            }

            // 优先级 4：Fail-Closed —— 若查询触及含脱敏规则的表，且该结果列既无明确 AST 证明安全、又无物理列名（派生/未知来源），默认全掩码
            boolean astProvedSafe = (astTaint != null && astTaint.provedSafe);
            if (!astProvedSafe && astResult.schema != null && astResult.schema.touchesSensitiveTable) {
                String origCol = normalizeId(meta.columnName());
                if (origCol.isEmpty()) {
                    resolved.put(i, ResolvedMask.fullMask(null, "来源不可判定敏感表派生列(默认全掩码)"));
                }
            }
        }

        return resolved;
    }

    private static DataMaskingRule matchByMetadata(RuleIndex ruleIndex, ResultColumnMeta meta) {
        if (meta == null) {
            return null;
        }
        String schema = normalizeId(meta.schemaName());
        String table = normalizeId(meta.tableName());
        String origCol = normalizeId(meta.columnName());
        String label = normalizeId(meta.label());

        if (!origCol.isEmpty()) {
            DataMaskingRule r = ruleIndex.matchPhysical(schema, table, origCol);
            if (r != null) {
                return r;
            }
        }
        if (!label.isEmpty() && !label.equals(origCol)) {
            DataMaskingRule r = ruleIndex.matchPhysical(schema, table, label);
            if (r != null) {
                return r;
            }
        }
        return null;
    }

    private static ColumnTaint[] mapTaintsToPositions(DerivedSchema schema, int colCount, List<ResultColumnMeta> resultColumns) {
        ColumnTaint[] out = new ColumnTaint[colCount];
        if (schema == null) {
            return out;
        }

        if (!schema.hasWildcard && schema.items.size() == colCount) {
            for (int i = 0; i < colCount; i++) {
                out[i] = schema.items.get(i).taint;
            }
            return out;
        }

        // 包含通配符（如 SELECT *, CONCAT(phone,'') AS x FROM users 或 SELECT id, u.* FROM users u）
        // 1) 从左侧对齐第一个通配符前的显式项
        int firstWildcard = -1;
        for (int i = 0; i < schema.items.size(); i++) {
            if (schema.items.get(i).wildcard) {
                firstWildcard = i;
                break;
            }
            if (i < colCount) {
                out[i] = schema.items.get(i).taint;
            }
        }

        // 2) 从右侧对齐最后一个通配符后的显式项
        int lastWildcard = -1;
        for (int i = schema.items.size() - 1; i >= 0; i--) {
            if (schema.items.get(i).wildcard) {
                lastWildcard = i;
                break;
            }
        }
        if (lastWildcard >= 0) {
            int suffixLen = schema.items.size() - 1 - lastWildcard;
            for (int offset = 0; offset < suffixLen; offset++) {
                int itemIdx = schema.items.size() - 1 - offset;
                int colIdx = colCount - 1 - offset;
                if (colIdx >= 0 && colIdx >= firstWildcard) {
                    out[colIdx] = schema.items.get(itemIdx).taint;
                }
            }
        }

        // 3) 若中间存在多个通配符夹着的显式项，按标签名补充匹配
        Map<String, ColumnTaint> byOutputName = new HashMap<>();
        for (ProjectedItem item : schema.items) {
            if (!item.wildcard && item.outputName != null && !item.outputName.isEmpty()) {
                byOutputName.merge(item.outputName, item.taint, ColumnTaint::merge);
            }
        }
        for (int i = 0; i < colCount; i++) {
            if (out[i] == null) {
                String lbl = normalizeId(resultColumns.get(i).label());
                if (byOutputName.containsKey(lbl)) {
                    out[i] = byOutputName.get(lbl);
                }
            }
        }
        return out;
    }

    private static AstAnalysisResult analyzeSql(String sql, String dbType, RuleIndex ruleIndex) {
        if (sql == null || sql.isBlank()) {
            return new AstAnalysisResult(false, false, null);
        }
        String clean = SqlQueryService.stripLeadingComments(sql.trim());
        String upper = clean.toUpperCase(Locale.ROOT);
        boolean looksLikeSelect = upper.startsWith("SELECT") || upper.startsWith("WITH") || upper.startsWith("(");

        DbType druidType = SqlQueryService.resolveDruidDbType(dbType);
        List<SQLStatement> statements;
        try {
            statements = SQLUtils.parseStatements(clean, druidType);
        } catch (Exception e) {
            log.warn("Masking AST parse failed (fail-closed if SELECT): {}", e.getMessage());
            return new AstAnalysisResult(looksLikeSelect, looksLikeSelect, null);
        }
        if (statements == null || statements.size() != 1) {
            return new AstAnalysisResult(looksLikeSelect, looksLikeSelect, null);
        }
        SQLStatement stmt = statements.get(0);
        if (!(stmt instanceof SQLSelectStatement selectStmt)) {
            return new AstAnalysisResult(false, false, null);
        }
        try {
            DerivedSchema schema = analyzeSelect(selectStmt.getSelect(), Collections.emptyMap(), null, ruleIndex);
            return new AstAnalysisResult(true, false, schema);
        } catch (Exception e) {
            log.warn("Masking AST analysis error (fail-closed): {}", e.getMessage());
            return new AstAnalysisResult(true, true, null);
        }
    }

    private static DerivedSchema analyzeSelect(SQLSelect select,
                                               Map<String, DerivedSchema> outerCtes,
                                               FromContext outerFrom,
                                               RuleIndex ruleIndex) {
        if (select == null || select.getQuery() == null) {
            return DerivedSchema.empty();
        }
        Map<String, DerivedSchema> ctes = new HashMap<>(outerCtes);
        SQLWithSubqueryClause withClause = select.getWithSubQuery();
        if (withClause != null && withClause.getEntries() != null) {
            for (SQLWithSubqueryClause.Entry entry : withClause.getEntries()) {
                String cteName = normalizeId(entry.getAlias());
                if (cteName.isEmpty()) {
                    continue;
                }
                DerivedSchema cteSchema = entry.getSubQuery() != null
                        ? analyzeSelect(entry.getSubQuery(), ctes, outerFrom, ruleIndex)
                        : DerivedSchema.empty();
                // 处理 WITH cte(a, b) AS (SELECT id, phone FROM users) 列别名重命名
                if (entry.getColumns() != null && !entry.getColumns().isEmpty()) {
                    cteSchema = cteSchema.renameColumns(entry.getColumns());
                }
                ctes.put(cteName, cteSchema);
            }
        }
        return analyzeQuery(select.getQuery(), ctes, outerFrom, ruleIndex);
    }

    private static DerivedSchema analyzeQuery(SQLSelectQuery query,
                                              Map<String, DerivedSchema> ctes,
                                              FromContext outerFrom,
                                              RuleIndex ruleIndex) {
        if (query instanceof SQLUnionQuery union) {
            List<SQLSelectQuery> branches = new ArrayList<>();
            collectUnionBranches(union, branches);
            List<DerivedSchema> schemas = new ArrayList<>(branches.size());
            for (SQLSelectQuery branch : branches) {
                schemas.add(analyzeQuery(branch, ctes, outerFrom, ruleIndex));
            }
            return mergeUnionSchemas(schemas);
        }
        if (query instanceof SQLSelectQueryBlock qb) {
            return analyzeQueryBlock(qb, ctes, outerFrom, ruleIndex);
        }
        return DerivedSchema.uncertain();
    }

    private static void collectUnionBranches(SQLSelectQuery query, List<SQLSelectQuery> out) {
        if (query instanceof SQLUnionQuery u) {
            collectUnionBranches(u.getLeft(), out);
            collectUnionBranches(u.getRight(), out);
        } else if (query != null) {
            out.add(query);
        }
    }

    private static DerivedSchema mergeUnionSchemas(List<DerivedSchema> branches) {
        if (branches.isEmpty()) {
            return DerivedSchema.empty();
        }
        DerivedSchema first = branches.get(0);
        boolean anyWildcard = false;
        boolean anyTouchesSensitive = false;
        int maxCols = 0;
        for (DerivedSchema b : branches) {
            if (b.hasWildcard) anyWildcard = true;
            if (b.touchesSensitiveTable) anyTouchesSensitive = true;
            maxCols = Math.max(maxCols, b.items.size());
        }

        if (anyWildcard) {
            // 若任一分支含通配符且触及敏感表，按名称尽力合并并保留不确定标记
            List<ProjectedItem> merged = new ArrayList<>();
            Map<String, ColumnTaint> byName = new LinkedHashMap<>();
            Set<PhysicalTable> underlying = new HashSet<>();
            for (DerivedSchema b : branches) {
                underlying.addAll(b.underlyingPhysicalTables);
                for (ProjectedItem item : b.items) {
                    if (!item.wildcard && !item.outputName.isEmpty()) {
                        byName.merge(item.outputName, item.taint, ColumnTaint::merge);
                    }
                }
            }
            for (int i = 0; i < first.items.size(); i++) {
                ProjectedItem fi = first.items.get(i);
                if (fi.wildcard) {
                    merged.add(fi);
                } else {
                    ColumnTaint t = fi.taint;
                    for (int bi = 1; bi < branches.size(); bi++) {
                        DerivedSchema other = branches.get(bi);
                        if (!other.hasWildcard && i < other.items.size()) {
                            t = ColumnTaint.merge(t, other.items.get(i).taint);
                        } else if (other.touchesSensitiveTable) {
                            t = ColumnTaint.merge(t, ColumnTaint.uncertain("UNION 含通配符敏感分支(默认全掩码)"));
                        }
                    }
                    merged.add(new ProjectedItem(fi.outputName, false, t));
                }
            }
            return new DerivedSchema(merged, true, anyTouchesSensitive, underlying);
        }

        List<ProjectedItem> mergedItems = new ArrayList<>(maxCols);
        Set<PhysicalTable> underlying = new HashSet<>();
        for (DerivedSchema b : branches) {
            underlying.addAll(b.underlyingPhysicalTables);
        }
        for (int i = 0; i < maxCols; i++) {
            String outName = i < first.items.size() ? first.items.get(i).outputName : ("col_" + i);
            ColumnTaint combined = ColumnTaint.safe();
            for (DerivedSchema b : branches) {
                if (i < b.items.size()) {
                    combined = ColumnTaint.merge(combined, b.items.get(i).taint);
                } else if (b.touchesSensitiveTable) {
                    combined = ColumnTaint.merge(combined, ColumnTaint.uncertain("UNION 列数不齐敏感分支(默认全掩码)"));
                }
            }
            mergedItems.add(new ProjectedItem(outName, false, combined));
        }
        return new DerivedSchema(mergedItems, false, anyTouchesSensitive, underlying);
    }

    private static DerivedSchema analyzeQueryBlock(SQLSelectQueryBlock qb,
                                                   Map<String, DerivedSchema> ctes,
                                                   FromContext outerFrom,
                                                   RuleIndex ruleIndex) {
        FromContext from = new FromContext(outerFrom, ruleIndex);
        collectTableSources(qb.getFrom(), ctes, from, ruleIndex);

        List<ProjectedItem> items = new ArrayList<>();
        boolean hasWildcard = false;
        boolean touchesSensitive = from.touchesSensitiveTable;

        for (SQLSelectItem selectItem : qb.getSelectList()) {
            SQLExpr expr = selectItem.getExpr();
            String alias = normalizeId(selectItem.getAlias());

            // 1. SELECT *
            if (expr instanceof SQLAllColumnExpr) {
                if (!from.orderedSources.isEmpty() && from.allSourcesAreExactDerived()) {
                    for (SourceBinding src : from.orderedSources) {
                        for (ProjectedItem pi : src.derived.items) {
                            items.add(pi);
                            if (pi.taint.isMasked()) touchesSensitive = true;
                        }
                    }
                } else {
                    hasWildcard = true;
                    items.add(ProjectedItem.wildcardItem());
                }
                continue;
            }

            // 2. SELECT t.*
            if (expr instanceof SQLPropertyExpr prop && "*".equals(prop.getName())) {
                String owner = extractOwnerQualifier(prop.getOwner());
                SourceBinding binding = from.findByAlias(owner);
                if (binding != null && binding.derived != null && !binding.derived.hasWildcard) {
                    for (ProjectedItem pi : binding.derived.items) {
                        items.add(pi);
                        if (pi.taint.isMasked()) touchesSensitive = true;
                    }
                } else {
                    hasWildcard = true;
                    items.add(ProjectedItem.wildcardItem());
                }
                continue;
            }

            // 3. 直接列引用（如 phone / u.phone / db.users.phone，允许任意 AS alias）
            if (expr instanceof SQLIdentifierExpr idExpr) {
                String col = normalizeId(idExpr.getName());
                ColumnTaint taint = from.resolveColumn(null, col);
                String outName = !alias.isEmpty() ? alias : col;
                if (taint.isMasked()) touchesSensitive = true;
                items.add(new ProjectedItem(outName, false, taint));
                continue;
            }
            if (expr instanceof SQLPropertyExpr propExpr) {
                String col = normalizeId(propExpr.getName());
                String owner = extractOwnerQualifier(propExpr.getOwner());
                ColumnTaint taint = from.resolveColumn(owner, col);
                String outName = !alias.isEmpty() ? alias : col;
                if (taint.isMasked()) touchesSensitive = true;
                items.add(new ProjectedItem(outName, false, taint));
                continue;
            }

            // 4. 任意函数/表达式/CASE/CAST/算术/标量子查询（只要引用了任何敏感列，升级为全掩码防变形绕过）
            ColumnTaint exprTaint = analyzeComplexExpression(expr, ctes, from, ruleIndex);
            if (exprTaint.isMasked()) {
                touchesSensitive = true;
            }
            String outName = !alias.isEmpty() ? alias : normalizeId(expr.toString());
            items.add(new ProjectedItem(outName, false, exprTaint));
        }

        return new DerivedSchema(items, hasWildcard, touchesSensitive, from.allPhysicalTables());
    }

    private static ColumnTaint analyzeComplexExpression(SQLExpr expr,
                                                        Map<String, DerivedSchema> ctes,
                                                        FromContext from,
                                                        RuleIndex ruleIndex) {
        if (expr == null) {
            return ColumnTaint.safe();
        }
        final boolean[] hitSensitive = {false};
        final DataMaskingRule[] firstRule = {null};
        final String[] hitReason = {null};

        expr.accept(new SQLASTVisitorAdapter() {
            @Override
            public boolean visit(SQLQueryExpr queryExpr) {
                // 标量子查询，例如 (SELECT phone FROM users LIMIT 1)
                DerivedSchema subSchema = analyzeSelect(queryExpr.getSubQuery(), ctes, from, ruleIndex);
                if (subSchema.hasAnyMaskedColumn() || (subSchema.hasWildcard && subSchema.touchesSensitiveTable)) {
                    hitSensitive[0] = true;
                    if (firstRule[0] == null) {
                        firstRule[0] = subSchema.firstMaskedRule();
                    }
                    hitReason[0] = "子查询涉及敏感列(全掩码)";
                }
                return false; // 已递归处理，避免外层混淆内层列
            }

            @Override
            public boolean visit(SQLPropertyExpr prop) {
                String col = normalizeId(prop.getName());
                if ("*".equals(col)) {
                    String owner = extractOwnerQualifier(prop.getOwner());
                    SourceBinding b = from.findByAlias(owner);
                    if (b == null || b.touchesSensitive()) {
                        hitSensitive[0] = true;
                        hitReason[0] = "表达式引用敏感表通配符(全掩码)";
                    }
                    return false;
                }
                String owner = extractOwnerQualifier(prop.getOwner());
                ColumnTaint t = from.resolveColumn(owner, col);
                if (t.isMasked()) {
                    hitSensitive[0] = true;
                    if (firstRule[0] == null) firstRule[0] = t.rule;
                    hitReason[0] = "表达式关联敏感列(全掩码)";
                }
                return false; // 不再进入 prop.getOwner()，防止将表别名误判为列名
            }

            @Override
            public boolean visit(SQLIdentifierExpr id) {
                // 排除被当作父级 PropertyExpr owner 的表别名
                SQLObject parent = id.getParent();
                if (parent instanceof SQLPropertyExpr p && p.getOwner() == id) {
                    return false;
                }
                // 排除函数名本身（仅访问函数参数）
                if (parent instanceof SQLMethodInvokeExpr m && m.getOwner() == id) {
                    return false;
                }
                String col = normalizeId(id.getName());
                if (col.isEmpty() || isSqlKeywordLiteral(col)) {
                    return false;
                }
                ColumnTaint t = from.resolveColumn(null, col);
                if (t.isMasked()) {
                    hitSensitive[0] = true;
                    if (firstRule[0] == null) firstRule[0] = t.rule;
                    hitReason[0] = "表达式关联敏感列(全掩码)";
                }
                return false;
            }
        });

        if (hitSensitive[0]) {
            return ColumnTaint.transformed(firstRule[0], hitReason[0]);
        }
        return ColumnTaint.safe();
    }

    private static void collectTableSources(SQLTableSource source,
                                            Map<String, DerivedSchema> ctes,
                                            FromContext from,
                                            RuleIndex ruleIndex) {
        if (source == null) {
            return;
        }
        if (source instanceof SQLJoinTableSource join) {
            collectTableSources(join.getLeft(), ctes, from, ruleIndex);
            collectTableSources(join.getRight(), ctes, from, ruleIndex);
            return;
        }
        if (source instanceof SQLExprTableSource ts) {
            String schema = normalizeId(ts.getSchema());
            String table = normalizeId(ts.getTableName());
            String alias = normalizeId(ts.getAlias());
            if (table.isEmpty() && ts.getExpr() != null) {
                table = normalizeId(ts.getExpr().toString());
            }
            // 判断是否引用了 CTE
            if (schema.isEmpty() && ctes.containsKey(table)) {
                DerivedSchema cteSchema = ctes.get(table);
                String effectiveAlias = !alias.isEmpty() ? alias : table;
                from.addDerived(effectiveAlias, cteSchema);
            } else {
                PhysicalTable pt = new PhysicalTable(schema, table);
                String effectiveAlias = !alias.isEmpty() ? alias : table;
                boolean sensitive = ruleIndex.tableHasAnyRule(schema, table);
                from.addPhysical(effectiveAlias, pt, sensitive);
            }
            return;
        }
        if (source instanceof SQLSubqueryTableSource sub) {
            DerivedSchema subSchema = analyzeSelect(sub.getSelect(), ctes, from.outerFrom, ruleIndex);
            String alias = normalizeId(sub.getAlias());
            from.addDerived(alias, subSchema);
            return;
        }
        if (source instanceof SQLUnionQueryTableSource unionTs) {
            DerivedSchema unionSchema = analyzeQuery(unionTs.getUnion(), ctes, from.outerFrom, ruleIndex);
            String alias = normalizeId(unionTs.getAlias());
            from.addDerived(alias, unionSchema);
            return;
        }
        // 其他未知表源：保守标记为可能触及敏感表
        from.touchesSensitiveTable = true;
    }

    private static String extractOwnerQualifier(SQLExpr owner) {
        if (owner == null) {
            return "";
        }
        if (owner instanceof SQLIdentifierExpr id) {
            return normalizeId(id.getName());
        }
        if (owner instanceof SQLPropertyExpr prop) {
            // db.table.col -> 返回 "db.table"
            String left = extractOwnerQualifier(prop.getOwner());
            String right = normalizeId(prop.getName());
            return left.isEmpty() ? right : (left + "." + right);
        }
        return normalizeId(owner.toString());
    }

    private static boolean isSqlKeywordLiteral(String lowerName) {
        return "null".equals(lowerName) || "true".equals(lowerName) || "false".equals(lowerName)
                || "current_timestamp".equals(lowerName) || "current_date".equals(lowerName)
                || "current_time".equals(lowerName) || "dual".equals(lowerName);
    }

    static String normalizeId(String raw) {
        if (raw == null) {
            return "";
        }
        String s = raw.trim();
        while (s.length() >= 2) {
            char f = s.charAt(0);
            char l = s.charAt(s.length() - 1);
            if ((f == '`' && l == '`') || (f == '"' && l == '"') || (f == '\'' && l == '\'') || (f == '[' && l == ']')) {
                s = s.substring(1, s.length() - 1).trim();
            } else {
                break;
            }
        }
        return s.toLowerCase(Locale.ROOT);
    }

    public static String friendlyName(String ruleType) {
        if (ruleType == null) return "动态脱敏";
        return switch (ruleType.toUpperCase(Locale.ROOT)) {
            case "PHONE" -> "手机号掩码";
            case "ID_CARD" -> "身份证掩码";
            case "NAME" -> "姓名掩码";
            case "EMAIL" -> "邮箱掩码";
            case "BANK_CARD" -> "银行卡掩码";
            case "ADDRESS" -> "地址掩码";
            case "PASSWORD", "FULL" -> "密码/全掩码";
            case "HASH_SHA256", "HASH" -> "Hash哈希掩码";
            case "CUSTOM_REGEX" -> "自定义正则脱敏";
            default -> ruleType + " 脱敏";
        };
    }

    // =========================================================================
    // 内部数据结构
    // =========================================================================

    private record AstAnalysisResult(boolean isSelectStatement, boolean parseFailed, DerivedSchema schema) {
    }

    private record PhysicalTable(String schema, String table) {
    }

    private static final class ColumnTaint {
        final DataMaskingRule rule;
        final boolean forceFullMask;
        final boolean provedSafe;
        final String reason;

        private ColumnTaint(DataMaskingRule rule, boolean forceFullMask, boolean provedSafe, String reason) {
            this.rule = rule;
            this.forceFullMask = forceFullMask;
            this.provedSafe = provedSafe;
            this.reason = reason;
        }

        static ColumnTaint safe() {
            return new ColumnTaint(null, false, true, null);
        }

        static ColumnTaint direct(DataMaskingRule rule) {
            return new ColumnTaint(rule, false, false, null);
        }

        static ColumnTaint transformed(DataMaskingRule rule, String reason) {
            return new ColumnTaint(rule, true, false, reason);
        }

        static ColumnTaint uncertain(String reason) {
            return new ColumnTaint(null, true, false, reason);
        }

        boolean isMasked() {
            return forceFullMask || rule != null;
        }

        static ColumnTaint merge(ColumnTaint a, ColumnTaint b) {
            if (a == null) return b;
            if (b == null) return a;
            if (a.forceFullMask || b.forceFullMask) {
                DataMaskingRule r = a.rule != null ? a.rule : b.rule;
                String reason = a.forceFullMask && a.reason != null ? a.reason : b.reason;
                return new ColumnTaint(r, true, false, reason);
            }
            if (a.rule != null && b.rule != null) {
                if (sameRuleType(a.rule, b.rule)) {
                    return a;
                }
                // UNION 两个分支有不同的敏感列规则，升级全掩码最安全
                return new ColumnTaint(a.rule, true, false, "多分支不同脱敏规则合并(全掩码)");
            }
            if (a.rule != null) return a;
            if (b.rule != null) return b;
            return (a.provedSafe && b.provedSafe) ? safe() : new ColumnTaint(null, false, false, null);
        }

        private static boolean sameRuleType(DataMaskingRule r1, DataMaskingRule r2) {
            return r1.getRuleType() != null && r1.getRuleType().equalsIgnoreCase(r2.getRuleType());
        }
    }

    private static final class ProjectedItem {
        final String outputName;
        final boolean wildcard;
        final ColumnTaint taint;

        ProjectedItem(String outputName, boolean wildcard, ColumnTaint taint) {
            this.outputName = outputName != null ? outputName : "";
            this.wildcard = wildcard;
            this.taint = taint;
        }

        static ProjectedItem wildcardItem() {
            return new ProjectedItem("*", true, null);
        }
    }

    private static final class DerivedSchema {
        final List<ProjectedItem> items;
        final boolean hasWildcard;
        final boolean touchesSensitiveTable;
        final Set<PhysicalTable> underlyingPhysicalTables;

        DerivedSchema(List<ProjectedItem> items, boolean hasWildcard, boolean touchesSensitiveTable, Set<PhysicalTable> underlying) {
            this.items = items;
            this.hasWildcard = hasWildcard;
            this.touchesSensitiveTable = touchesSensitiveTable;
            this.underlyingPhysicalTables = underlying != null ? underlying : Collections.emptySet();
        }

        static DerivedSchema empty() {
            return new DerivedSchema(Collections.emptyList(), false, false, Collections.emptySet());
        }

        static DerivedSchema uncertain() {
            return new DerivedSchema(Collections.emptyList(), true, true, Collections.emptySet());
        }

        DerivedSchema renameColumns(List<SQLName> aliasColumns) {
            if (hasWildcard || aliasColumns == null || aliasColumns.isEmpty()) {
                return this;
            }
            List<ProjectedItem> renamed = new ArrayList<>(items.size());
            for (int i = 0; i < items.size(); i++) {
                ProjectedItem old = items.get(i);
                String newName = i < aliasColumns.size() ? normalizeId(aliasColumns.get(i).getSimpleName()) : old.outputName;
                renamed.add(new ProjectedItem(newName, old.wildcard, old.taint));
            }
            return new DerivedSchema(renamed, false, touchesSensitiveTable, underlyingPhysicalTables);
        }

        ColumnTaint resolveColumn(String colName, RuleIndex ruleIndex) {
            // 1. 优先匹配显式输出列
            for (ProjectedItem item : items) {
                if (!item.wildcard && colName.equals(item.outputName)) {
                    return item.taint;
                }
            }
            // 2. 若子查询含 SELECT *，检查底层物理表是否存在该敏感列
            if (hasWildcard) {
                for (PhysicalTable pt : underlyingPhysicalTables) {
                    DataMaskingRule r = ruleIndex.matchPhysical(pt.schema(), pt.table(), colName);
                    if (r != null) {
                        return ColumnTaint.direct(r);
                    }
                }
            }
            return null;
        }

        boolean hasAnyMaskedColumn() {
            for (ProjectedItem item : items) {
                if (!item.wildcard && item.taint != null && item.taint.isMasked()) {
                    return true;
                }
            }
            return false;
        }

        DataMaskingRule firstMaskedRule() {
            for (ProjectedItem item : items) {
                if (!item.wildcard && item.taint != null && item.taint.rule != null) {
                    return item.taint.rule;
                }
            }
            return null;
        }
    }

    private static final class SourceBinding {
        final String alias;
        final PhysicalTable physical;
        final DerivedSchema derived;
        final boolean sensitive;

        SourceBinding(String alias, PhysicalTable physical, DerivedSchema derived, boolean sensitive) {
            this.alias = alias != null ? alias : "";
            this.physical = physical;
            this.derived = derived;
            this.sensitive = sensitive;
        }

        boolean touchesSensitive() {
            return sensitive || (derived != null && derived.touchesSensitiveTable);
        }
    }

    private static final class FromContext {
        final FromContext outerFrom;
        final RuleIndex ruleIndex;
        final List<SourceBinding> orderedSources = new ArrayList<>();
        final Map<String, SourceBinding> byAlias = new HashMap<>();
        boolean touchesSensitiveTable = false;

        FromContext(FromContext outerFrom, RuleIndex ruleIndex) {
            this.outerFrom = outerFrom;
            this.ruleIndex = ruleIndex;
        }

        void addPhysical(String alias, PhysicalTable pt, boolean sensitive) {
            SourceBinding b = new SourceBinding(alias, pt, null, sensitive);
            orderedSources.add(b);
            if (!alias.isEmpty()) byAlias.put(alias, b);
            if (!pt.table().isEmpty()) byAlias.putIfAbsent(pt.table(), b);
            if (!pt.schema().isEmpty() && !pt.table().isEmpty()) {
                byAlias.putIfAbsent(pt.schema() + "." + pt.table(), b);
            }
            if (sensitive) touchesSensitiveTable = true;
        }

        void addDerived(String alias, DerivedSchema schema) {
            boolean sensitive = schema != null && (schema.touchesSensitiveTable || schema.hasAnyMaskedColumn());
            SourceBinding b = new SourceBinding(alias, null, schema, sensitive);
            orderedSources.add(b);
            if (!alias.isEmpty()) byAlias.put(alias, b);
            if (sensitive) touchesSensitiveTable = true;
        }

        boolean allSourcesAreExactDerived() {
            for (SourceBinding b : orderedSources) {
                if (b.derived == null || b.derived.hasWildcard) {
                    return false;
                }
            }
            return true;
        }

        Set<PhysicalTable> allPhysicalTables() {
            Set<PhysicalTable> set = new HashSet<>();
            for (SourceBinding b : orderedSources) {
                if (b.physical != null) {
                    set.add(b.physical);
                } else if (b.derived != null) {
                    set.addAll(b.derived.underlyingPhysicalTables);
                }
            }
            return set;
        }

        SourceBinding findByAlias(String owner) {
            if (owner == null || owner.isEmpty()) {
                return null;
            }
            SourceBinding direct = byAlias.get(owner);
            if (direct != null) {
                return direct;
            }
            // 支持 db.table 限定名直接匹配
            int dot = owner.lastIndexOf('.');
            if (dot >= 0) {
                SourceBinding byTable = byAlias.get(owner.substring(dot + 1));
                if (byTable != null) {
                    return byTable;
                }
            }
            return outerFrom != null ? outerFrom.findByAlias(owner) : null;
        }

        ColumnTaint resolveColumn(String owner, String colName) {
            if (colName == null || colName.isEmpty()) {
                return ColumnTaint.safe();
            }
            // 1. 明确带表别名/表名限定（如 u.phone 或 other_db.users.phone）
            if (owner != null && !owner.isEmpty()) {
                SourceBinding binding = findByAlias(owner);
                if (binding != null) {
                    if (binding.derived != null) {
                        ColumnTaint ct = binding.derived.resolveColumn(colName, ruleIndex);
                        if (ct != null) return ct;
                        return ColumnTaint.safe();
                    }
                    if (binding.physical != null) {
                        DataMaskingRule r = ruleIndex.matchPhysical(binding.physical.schema(), binding.physical.table(), colName);
                        return r != null ? ColumnTaint.direct(r) : ColumnTaint.safe();
                    }
                }
                // 未在 FROM 匹配到的限定名，尝试直接按 owner 解析为 schema.table 或 table
                String schema = "";
                String table = owner;
                int dot = owner.indexOf('.');
                if (dot > 0) {
                    schema = owner.substring(0, dot);
                    table = owner.substring(dot + 1);
                }
                DataMaskingRule fallback = ruleIndex.matchPhysical(schema, table, colName);
                return fallback != null ? ColumnTaint.direct(fallback) : ColumnTaint.safe();
            }

            // 2. 非限定列名：依次在当前 FROM 所有源中检索，合并命中规则
            ColumnTaint matched = null;
            for (SourceBinding b : orderedSources) {
                if (b.derived != null) {
                    ColumnTaint ct = b.derived.resolveColumn(colName, ruleIndex);
                    if (ct != null) {
                        matched = ColumnTaint.merge(matched, ct);
                    }
                } else if (b.physical != null) {
                    DataMaskingRule r = ruleIndex.matchPhysical(b.physical.schema(), b.physical.table(), colName);
                    if (r != null) {
                        matched = ColumnTaint.merge(matched, ColumnTaint.direct(r));
                    }
                }
            }
            if (matched != null && matched.isMasked()) {
                return matched;
            }
            if (outerFrom != null) {
                ColumnTaint outerTaint = outerFrom.resolveColumn(null, colName);
                if (outerTaint != null && outerTaint.isMasked()) {
                    return outerTaint;
                }
            }
            // 如果无 FROM 子句或未能匹配到具体表但当前库存在同名列脱敏规则（如某些特殊视图），按列名兜底
            if (orderedSources.isEmpty()) {
                DataMaskingRule byCol = ruleIndex.matchColumnOnly(colName);
                if (byCol != null) {
                    return ColumnTaint.direct(byCol);
                }
            }
            return ColumnTaint.safe();
        }
    }

    private static final class RuleIndex {
        private final String currentDb;
        private final Map<String, DataMaskingRule> byDbTableCol = new HashMap<>();
        private final Map<String, DataMaskingRule> byTableCol = new HashMap<>();
        private final Map<String, DataMaskingRule> byColCurrentDb = new HashMap<>();
        private final Map<String, DataMaskingRule> byColAnyDb = new HashMap<>();
        private final Set<String> sensitiveDbTables = new HashSet<>();
        private final Set<String> sensitiveTables = new HashSet<>();
        private final Set<String> configuredDbs = new HashSet<>();

        RuleIndex(String currentDb, List<DataMaskingRule> rules) {
            this.currentDb = normalizeId(currentDb);
            for (DataMaskingRule r : rules) {
                if (r == null) continue;
                if (r.getStatus() != null && r.getStatus() != 1) continue;
                if (r.getRuleType() == null || r.getRuleType().isBlank() || "NONE".equalsIgnoreCase(r.getRuleType())) {
                    continue;
                }
                String db = normalizeId(r.getDbName());
                String tbl = normalizeId(r.getTableName());
                String col = normalizeId(r.getColumnName());
                if (col.isEmpty()) continue;

                if (!db.isEmpty()) {
                    configuredDbs.add(db);
                }
                if (!db.isEmpty() && !tbl.isEmpty()) {
                    byDbTableCol.put(db + "." + tbl + "." + col, r);
                    sensitiveDbTables.add(db + "." + tbl);
                }
                if (!tbl.isEmpty()) {
                    sensitiveTables.add(tbl);
                    // 当前库的规则优先覆盖其他库的同名表
                    if (this.currentDb.equals(db) || !byTableCol.containsKey(tbl + "." + col)) {
                        byTableCol.put(tbl + "." + col, r);
                    }
                }
                if (this.currentDb.isEmpty() || this.currentDb.equals(db)) {
                    byColCurrentDb.putIfAbsent(col, r);
                }
                byColAnyDb.putIfAbsent(col, r);
            }
        }

        boolean isEmpty() {
            return byColAnyDb.isEmpty();
        }

        boolean tableHasAnyRule(String schema, String table) {
            String tbl = normalizeId(table);
            if (tbl.isEmpty()) return false;
            String sch = normalizeId(schema);
            if (!sch.isEmpty()) {
                return sensitiveDbTables.contains(sch + "." + tbl);
            }
            if (!currentDb.isEmpty() && sensitiveDbTables.contains(currentDb + "." + tbl)) {
                return true;
            }
            return sensitiveTables.contains(tbl);
        }

        DataMaskingRule matchPhysical(String schema, String table, String col) {
            String c = normalizeId(col);
            if (c.isEmpty()) return null;
            String sch = normalizeId(schema);
            String tbl = normalizeId(table);

            if (!sch.isEmpty() && !tbl.isEmpty()) {
                DataMaskingRule exact = byDbTableCol.get(sch + "." + tbl + "." + c);
                if (exact != null) return exact;
                // 兼容 PostgreSQL/openGauss 返回 schema="public" 而规则按 dbName 存储的场景
                if ("public".equals(sch) || sch.equals(currentDb) || (!configuredDbs.isEmpty() && !configuredDbs.contains(sch) && !currentDb.isEmpty())) {
                    DataMaskingRule inCurr = byDbTableCol.get(currentDb + "." + tbl + "." + c);
                    if (inCurr != null) return inCurr;
                }
                if (configuredDbs.contains(sch)) {
                    return null;
                }
                return byTableCol.get(tbl + "." + c);
            }
            if (!tbl.isEmpty()) {
                if (!currentDb.isEmpty()) {
                    DataMaskingRule inCurr = byDbTableCol.get(currentDb + "." + tbl + "." + c);
                    if (inCurr != null) return inCurr;
                }
                return byTableCol.get(tbl + "." + c);
            }
            return matchColumnOnly(c);
        }

        DataMaskingRule matchColumnOnly(String col) {
            String c = normalizeId(col);
            DataMaskingRule r = byColCurrentDb.get(c);
            return r != null ? r : byColAnyDb.get(c);
        }
    }
}
