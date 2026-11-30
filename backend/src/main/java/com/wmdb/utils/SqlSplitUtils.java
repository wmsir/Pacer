package com.wmdb.utils;

import java.util.ArrayList;
import java.util.List;

/**
 * SQL 语句词法拆分工具类
 * <p>
 * 完整解析单引号字符串、双引号字符串、反引号标识符（含反斜杠与双引号转义），
 * 以及 -- 行注释、# MySQL 行注释和 /* ... *&#47; 块注释，
 * 杜绝 /* ' *&#47; 注释内引号引发的词法脱同步与单语句只读校验绕过。
 * </p>
 */
public class SqlSplitUtils {

    private SqlSplitUtils() {
    }

    /**
     * 安全按分号拆分 SQL 语句，正确处理字符串字面量、标识符引号及三类 SQL 注释。
     * 保留注释文本供预期行数解析器提取注解，但注释内的引号与分号绝不会干扰语句边界。
     */
    public static List<String> split(String script) {
        List<String> statements = new ArrayList<>();
        if (script == null || script.trim().isEmpty()) {
            return statements;
        }

        StringBuilder currentStmt = new StringBuilder();
        int len = script.length();

        boolean inSingleQuote = false;
        boolean inDoubleQuote = false;
        boolean inBacktick = false;
        boolean inLineComment = false;
        boolean inBlockComment = false;

        for (int i = 0; i < len; i++) {
            char c = script.charAt(i);
            char next = (i + 1 < len) ? script.charAt(i + 1) : '\0';

            if (inLineComment) {
                currentStmt.append(c);
                if (c == '\n') {
                    inLineComment = false;
                }
                continue;
            }

            if (inBlockComment) {
                currentStmt.append(c);
                if (c == '*' && next == '/') {
                    currentStmt.append(next);
                    i++;
                    inBlockComment = false;
                }
                continue;
            }

            if (inSingleQuote) {
                currentStmt.append(c);
                if (c == '\\' && i + 1 < len) {
                    currentStmt.append(next);
                    i++;
                } else if (c == '\'') {
                    if (next == '\'') {
                        currentStmt.append(next);
                        i++;
                    } else {
                        inSingleQuote = false;
                    }
                }
                continue;
            }

            if (inDoubleQuote) {
                currentStmt.append(c);
                if (c == '\\' && i + 1 < len) {
                    currentStmt.append(next);
                    i++;
                } else if (c == '"') {
                    if (next == '"') {
                        currentStmt.append(next);
                        i++;
                    } else {
                        inDoubleQuote = false;
                    }
                }
                continue;
            }

            if (inBacktick) {
                currentStmt.append(c);
                if (c == '`') {
                    if (next == '`') {
                        currentStmt.append(next);
                        i++;
                    } else {
                        inBacktick = false;
                    }
                }
                continue;
            }

            // 普通 SQL 代码上下文
            if (c == '-' && next == '-') {
                // 标准 SQL 注释及 MySQL -- 注释
                inLineComment = true;
                currentStmt.append(c).append(next);
                i++;
            } else if (c == '#') {
                // MySQL # 行注释
                inLineComment = true;
                currentStmt.append(c);
            } else if (c == '/' && next == '*') {
                // 块注释 /* ... */
                inBlockComment = true;
                currentStmt.append(c).append(next);
                i++;
            } else if (c == '\'') {
                inSingleQuote = true;
                currentStmt.append(c);
            } else if (c == '"') {
                inDoubleQuote = true;
                currentStmt.append(c);
            } else if (c == '`') {
                inBacktick = true;
                currentStmt.append(c);
            } else if (c == ';') {
                String stmt = currentStmt.toString().trim();
                if (!stmt.isEmpty()) {
                    statements.add(stmt);
                }
                currentStmt.setLength(0);
            } else {
                currentStmt.append(c);
            }
        }

        String lastStmt = currentStmt.toString().trim();
        if (!lastStmt.isEmpty()) {
            statements.add(lastStmt);
        }
        return statements;
    }
}
