package com.wmdb.security;

import com.alibaba.druid.DbType;
import com.alibaba.druid.sql.SQLUtils;
import com.alibaba.druid.sql.ast.SQLLimit;
import com.alibaba.druid.sql.ast.SQLObject;
import com.alibaba.druid.sql.ast.SQLStatement;
import com.alibaba.druid.sql.ast.expr.SQLBinaryExpr;
import com.alibaba.druid.sql.ast.expr.SQLCharExpr;
import com.alibaba.druid.sql.ast.expr.SQLHexExpr;
import com.alibaba.druid.sql.ast.expr.SQLIntegerExpr;
import com.alibaba.druid.sql.ast.expr.SQLNCharExpr;
import com.alibaba.druid.sql.ast.expr.SQLNumberExpr;
import com.alibaba.druid.sql.visitor.SQLASTVisitorAdapter;
import com.wmdb.service.NoSqlMaskingSanitizer;
import com.wmdb.service.SqlQueryService;

import java.util.List;
import java.util.regex.Pattern;

/**
 * AI 出站 SQL 字面量与敏感信息前置清洗器（P1 防敏感数据经外部大模型出境）
 * <p>
 * 1. 基于 Druid AST 剥离 SQL 中的全部字符串与数值常量（替换为类型化安全占位符），同时剥离可能含业务明文的注释；
 * 2. 对无法 AST 解析的方言语句、执行计划或报错日志执行词法字符串脱敏与高敏正则（手机号/身份证/银行卡/邮箱/连接串密码/Token）兜底清洗。
 * </p>
 */
public final class AiSqlSanitizer {

    public static final String REDACTED_STR_PLACEHOLDER = "<REDACTED_STR>";
    private static final Pattern BLOCK_COMMENT = Pattern.compile("/\\*[\\s\\S]*?\\*/");
    private static final Pattern LINE_COMMENT = Pattern.compile("(?m)(?:--[^\\r\\n]*|#[^\\r\\n]*)");
    private static final Pattern SINGLE_QUOTED_LITERAL = Pattern.compile("'(?:''|\\\\'|[^'])*'");
    private static final Pattern PG_DOLLAR_QUOTED_LITERAL = Pattern.compile("\\$([A-Za-z_][A-Za-z0-9_]*)?\\$[\\s\\S]*?\\$\\1\\$");
    private static final Pattern HEX_OR_BIN_LITERAL = Pattern.compile("(?i)(?:\\b0x[0-9a-f]{2,}\\b|\\b[xb]'[^']*')");
    private static final Pattern URI_PASSWORD = Pattern.compile("([a-zA-Z][a-zA-Z0-9+.\\-]{1,24}://[^:/@\\s]{1,128}:)([^@\\s/]{1,256})@");
    private static final Pattern BEARER_AUTH = Pattern.compile("(?i)(\\bAuthorization\\s*:\\s*Bearer\\s+)([A-Za-z0-9._\\-+/=]{8,})");

    private AiSqlSanitizer() {
    }

    /**
     * 对拟发送给 AI 模型的 SQL 进行 AST 级字面量脱敏与注释剥离。
     */
    public static String sanitizeSqlForLlm(String rawSql, String dbType) {
        if (rawSql == null || rawSql.isBlank()) {
            return "";
        }
        DbType druidType = SqlQueryService.resolveDruidDbType(dbType);
        try {
            List<SQLStatement> statements = SQLUtils.parseStatements(rawSql, druidType);
            if (statements != null && !statements.isEmpty()) {
                StringBuilder out = new StringBuilder();
                for (SQLStatement stmt : statements) {
                    stmt.accept(new SQLASTVisitorAdapter() {
                        @Override
                        public void preVisit(SQLObject x) {
                            if (x != null) {
                                if (x.hasBeforeComment() && x.getBeforeCommentsDirect() != null) {
                                    x.getBeforeCommentsDirect().clear();
                                }
                                if (x.hasAfterComment() && x.getAfterCommentsDirect() != null) {
                                    x.getAfterCommentsDirect().clear();
                                }
                            }
                        }

                        @Override
                        public boolean visit(SQLCharExpr x) {
                            x.setText(REDACTED_STR_PLACEHOLDER);
                            return false;
                        }

                        @Override
                        public boolean visit(SQLNCharExpr x) {
                            x.setText(REDACTED_STR_PLACEHOLDER);
                            return false;
                        }

                        @Override
                        public boolean visit(SQLHexExpr x) {
                            SQLUtils.replaceInParent(x, new SQLCharExpr(REDACTED_STR_PLACEHOLDER));
                            return false;
                        }

                        @Override
                        public boolean visit(SQLBinaryExpr x) {
                            SQLUtils.replaceInParent(x, new SQLCharExpr(REDACTED_STR_PLACEHOLDER));
                            return false;
                        }

                        @Override
                        public boolean visit(SQLIntegerExpr x) {
                            if (!isStructuralLimitOrOffset(x)) {
                                x.setNumber(0);
                            }
                            return false;
                        }

                        @Override
                        public boolean visit(SQLNumberExpr x) {
                            if (!isStructuralLimitOrOffset(x)) {
                                x.setNumber(0);
                            }
                            return false;
                        }
                    });
                    if (out.length() > 0) {
                        out.append(";\n");
                    }
                    out.append(SQLUtils.toSQLString(stmt, druidType));
                }
                String cleaned = BLOCK_COMMENT.matcher(out.toString()).replaceAll(" ");
                cleaned = LINE_COMMENT.matcher(cleaned).replaceAll(" ");
                cleaned = PG_DOLLAR_QUOTED_LITERAL.matcher(cleaned).replaceAll("'" + REDACTED_STR_PLACEHOLDER + "'");
                cleaned = HEX_OR_BIN_LITERAL.matcher(cleaned).replaceAll("'" + REDACTED_STR_PLACEHOLDER + "'");
                return scrubFreeTextForLlm(cleaned);
            }
        } catch (Exception ignored) {
            // 不可解析语句走词法与正则兜底清洗
        }
        return sanitizeLexicalSqlFallback(rawSql);
    }

    /**
     * 清洗自由文本（如执行计划、报错堆栈、慢查询日志）中的凭据、字面量与个人隐私信息。
     */
    public static String scrubFreeTextForLlm(String text) {
        if (text == null || text.isEmpty()) {
            return "";
        }
        String out = URI_PASSWORD.matcher(text).replaceAll("$1[REDACTED_SECRET]@");
        out = BEARER_AUTH.matcher(out).replaceAll("$1[REDACTED_SECRET]");
        return NoSqlMaskingSanitizer.maskSensitivePatternsInText(out);
    }

    private static String sanitizeLexicalSqlFallback(String rawSql) {
        String noComments = BLOCK_COMMENT.matcher(rawSql).replaceAll(" ");
        noComments = LINE_COMMENT.matcher(noComments).replaceAll(" ");
        String noDollar = PG_DOLLAR_QUOTED_LITERAL.matcher(noComments).replaceAll("'" + REDACTED_STR_PLACEHOLDER + "'");
        String noHexBin = HEX_OR_BIN_LITERAL.matcher(noDollar).replaceAll("'" + REDACTED_STR_PLACEHOLDER + "'");
        String noStrings = SINGLE_QUOTED_LITERAL.matcher(noHexBin).replaceAll("'" + REDACTED_STR_PLACEHOLDER + "'");
        return scrubFreeTextForLlm(noStrings);
    }

    private static boolean isStructuralLimitOrOffset(SQLObject node) {
        SQLObject p = node != null ? node.getParent() : null;
        return p instanceof SQLLimit;
    }
}
