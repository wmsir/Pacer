package com.wmdb.utils;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * 方言感知 SQL 语句词法拆分与注释剥离工具类
 * <p>
 * 1. MySQL / TiDB / OceanBase 模式支持反斜杠转义 (\')、双引号字符串、反引号与 # 行注释；
 * 2. PostgreSQL / openGauss / Kingbase / Oracle / DM / SQLite / MSSQL 模式禁用单引号内反斜杠转义（仅 '' 转义），
 *    并在 PostgreSQL 系方言中支持 $tag$...$tag$ 美元引号字符串，彻底阻断 \' 引号逃逸导致的多语句走私；
 * 3. 完整识别 -- 行注释、# MySQL 行注释与 /* ... *&#47; 块注释，杜绝注释内引号引发词法脱同步。
 * </p>
 */
public class SqlSplitUtils {

    private SqlSplitUtils() {
    }

    /**
     * 向后兼容默认入口（MySQL 模式）
     */
    public static List<String> split(String script) {
        return split(script, "mysql");
    }

    /**
     * BH2: 方言感知安全按分号拆分 SQL 语句
     */
    public static List<String> split(String script, String dbType) {
        List<String> statements = new ArrayList<>();
        if (script == null || script.trim().isEmpty()) {
            return statements;
        }

        boolean backslashEscape = usesBackslashStringEscapes(dbType);
        boolean hashComment = usesHashLineComments(dbType);
        boolean dollarQuoting = supportsDollarQuoting(dbType);

        StringBuilder currentStmt = new StringBuilder();
        int len = script.length();

        boolean inSingleQuote = false;
        boolean inDoubleQuote = false;
        boolean inBacktick = false;
        boolean inLineComment = false;
        boolean inBlockComment = false;
        String activeDollarTag = null;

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

            if (activeDollarTag != null) {
                if (script.startsWith(activeDollarTag, i)) {
                    currentStmt.append(activeDollarTag);
                    i += activeDollarTag.length() - 1;
                    activeDollarTag = null;
                } else {
                    currentStmt.append(c);
                }
                continue;
            }

            if (inSingleQuote) {
                currentStmt.append(c);
                if (backslashEscape && c == '\\' && i + 1 < len) {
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
                if (backslashEscape && c == '\\' && i + 1 < len) {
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
                inLineComment = true;
                currentStmt.append(c).append(next);
                i++;
            } else if (hashComment && c == '#') {
                inLineComment = true;
                currentStmt.append(c);
            } else if (c == '/' && next == '*') {
                inBlockComment = true;
                currentStmt.append(c).append(next);
                i++;
            } else if (dollarQuoting && c == '$') {
                String tag = matchDollarQuoteTag(script, i);
                if (tag != null) {
                    activeDollarTag = tag;
                    currentStmt.append(tag);
                    i += tag.length() - 1;
                } else {
                    currentStmt.append(c);
                }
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

    /**
     * 方言感知剥离所有注释（字符串字面量与标识符内部保持原样），每个注释替换为空格以防止相邻词法粘连
     */
    public static String stripComments(String sql, String dbType) {
        if (sql == null || sql.isEmpty()) {
            return "";
        }
        boolean backslashEscape = usesBackslashStringEscapes(dbType);
        boolean hashComment = usesHashLineComments(dbType);
        boolean dollarQuoting = supportsDollarQuoting(dbType);

        StringBuilder out = new StringBuilder(sql.length());
        int len = sql.length();

        boolean inSingleQuote = false;
        boolean inDoubleQuote = false;
        boolean inBacktick = false;
        boolean inLineComment = false;
        boolean inBlockComment = false;
        String activeDollarTag = null;

        for (int i = 0; i < len; i++) {
            char c = sql.charAt(i);
            char next = (i + 1 < len) ? sql.charAt(i + 1) : '\0';

            if (inLineComment) {
                if (c == '\n') {
                    inLineComment = false;
                    out.append(' ');
                }
                continue;
            }
            if (inBlockComment) {
                if (c == '*' && next == '/') {
                    i++;
                    inBlockComment = false;
                    out.append(' ');
                }
                continue;
            }
            if (activeDollarTag != null) {
                if (sql.startsWith(activeDollarTag, i)) {
                    out.append(activeDollarTag);
                    i += activeDollarTag.length() - 1;
                    activeDollarTag = null;
                } else {
                    out.append(c);
                }
                continue;
            }
            if (inSingleQuote) {
                out.append(c);
                if (backslashEscape && c == '\\' && i + 1 < len) {
                    out.append(next);
                    i++;
                } else if (c == '\'') {
                    if (next == '\'') {
                        out.append(next);
                        i++;
                    } else {
                        inSingleQuote = false;
                    }
                }
                continue;
            }
            if (inDoubleQuote) {
                out.append(c);
                if (backslashEscape && c == '\\' && i + 1 < len) {
                    out.append(next);
                    i++;
                } else if (c == '"') {
                    if (next == '"') {
                        out.append(next);
                        i++;
                    } else {
                        inDoubleQuote = false;
                    }
                }
                continue;
            }
            if (inBacktick) {
                out.append(c);
                if (c == '`') {
                    if (next == '`') {
                        out.append(next);
                        i++;
                    } else {
                        inBacktick = false;
                    }
                }
                continue;
            }

            if (c == '-' && next == '-') {
                inLineComment = true;
                i++;
            } else if (hashComment && c == '#') {
                inLineComment = true;
            } else if (c == '/' && next == '*') {
                inBlockComment = true;
                i++;
            } else if (dollarQuoting && c == '$') {
                String tag = matchDollarQuoteTag(sql, i);
                if (tag != null) {
                    activeDollarTag = tag;
                    out.append(tag);
                    i += tag.length() - 1;
                } else {
                    out.append(c);
                }
            } else if (c == '\'') {
                inSingleQuote = true;
                out.append(c);
            } else if (c == '"') {
                inDoubleQuote = true;
                out.append(c);
            } else if (c == '`') {
                inBacktick = true;
                out.append(c);
            } else {
                out.append(c);
            }
        }
        return out.toString();
    }

    public static boolean usesBackslashStringEscapes(String dbType) {
        if (dbType == null || dbType.trim().isEmpty()) {
            return true;
        }
        String norm = dbType.trim().toLowerCase(Locale.ROOT);
        return switch (norm) {
            case "postgresql", "postgres", "pg", "opengauss", "kingbase",
                 "oracle", "dameng", "dm", "sqlite", "mssql", "sqlserver" -> false;
            default -> true;
        };
    }

    public static boolean usesHashLineComments(String dbType) {
        return usesBackslashStringEscapes(dbType);
    }

    public static boolean supportsDollarQuoting(String dbType) {
        if (dbType == null || dbType.trim().isEmpty()) {
            return false;
        }
        String norm = dbType.trim().toLowerCase(Locale.ROOT);
        return "postgresql".equals(norm)
                || "postgres".equals(norm)
                || "pg".equals(norm)
                || "opengauss".equals(norm)
                || "kingbase".equals(norm);
    }

    private static String matchDollarQuoteTag(String s, int start) {
        int len = s.length();
        if (start >= len || s.charAt(start) != '$') {
            return null;
        }
        if (start + 1 < len && s.charAt(start + 1) == '$') {
            return "$$";
        }
        if (start + 1 >= len) {
            return null;
        }
        char first = s.charAt(start + 1);
        if (!Character.isLetter(first) && first != '_') {
            return null;
        }
        int j = start + 2;
        while (j < len) {
            char ch = s.charAt(j);
            if (ch == '$') {
                return s.substring(start, j + 1);
            }
            if (!Character.isLetterOrDigit(ch) && ch != '_') {
                return null;
            }
            j++;
        }
        return null;
    }
}
