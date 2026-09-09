package com.sqlmanager.common.util;

import java.util.ArrayList;
import java.util.List;

/**
 * 按语句分号拆分 DDL，同时保留字符串、标识符和注释中的分号。
 *
 * <p>迁移生成的 DDL 可能包含表/列注释，注释文本中允许出现分号。简单调用
 * {@code String.split(";")} 会把这类合法 SQL 截断，因此只把普通 SQL 上下文中的分号视为边界。</p>
 */
public final class SqlStatementSplitter {

    private SqlStatementSplitter() {
    }

    public static List<String> split(String script) {
        List<String> statements = new ArrayList<>();
        if (script == null || script.trim().isEmpty()) {
            return statements;
        }

        StringBuilder current = new StringBuilder();
        Mode mode = Mode.NORMAL;
        for (int i = 0; i < script.length(); i++) {
            char ch = script.charAt(i);
            char next = i + 1 < script.length() ? script.charAt(i + 1) : '\0';

            switch (mode) {
                case SINGLE_QUOTE:
                    current.append(ch);
                    if (ch == '\'' && next == '\'') {
                        current.append(next);
                        i++;
                    } else if (ch == '\'') {
                        mode = Mode.NORMAL;
                    }
                    break;
                case DOUBLE_QUOTE:
                    current.append(ch);
                    if (ch == '"' && next == '"') {
                        current.append(next);
                        i++;
                    } else if (ch == '"') {
                        mode = Mode.NORMAL;
                    }
                    break;
                case BACKTICK:
                    current.append(ch);
                    if (ch == '`' && next == '`') {
                        current.append(next);
                        i++;
                    } else if (ch == '`') {
                        mode = Mode.NORMAL;
                    }
                    break;
                case BRACKET:
                    current.append(ch);
                    if (ch == ']' && next == ']') {
                        current.append(next);
                        i++;
                    } else if (ch == ']') {
                        mode = Mode.NORMAL;
                    }
                    break;
                case LINE_COMMENT:
                    current.append(ch);
                    if (ch == '\n' || ch == '\r') {
                        mode = Mode.NORMAL;
                    }
                    break;
                case BLOCK_COMMENT:
                    current.append(ch);
                    if (ch == '*' && next == '/') {
                        current.append(next);
                        i++;
                        mode = Mode.NORMAL;
                    }
                    break;
                case NORMAL:
                default:
                    if (ch == ';') {
                        addIfPresent(statements, current);
                    } else {
                        current.append(ch);
                        if (ch == '\'') {
                            mode = Mode.SINGLE_QUOTE;
                        } else if (ch == '"') {
                            mode = Mode.DOUBLE_QUOTE;
                        } else if (ch == '`') {
                            mode = Mode.BACKTICK;
                        } else if (ch == '[') {
                            mode = Mode.BRACKET;
                        } else if (ch == '-' && next == '-') {
                            current.append(next);
                            i++;
                            mode = Mode.LINE_COMMENT;
                        } else if (ch == '/' && next == '*') {
                            current.append(next);
                            i++;
                            mode = Mode.BLOCK_COMMENT;
                        }
                    }
                    break;
            }
        }
        addIfPresent(statements, current);
        return statements;
    }

    private static void addIfPresent(List<String> statements, StringBuilder statement) {
        String value = statement.toString().trim();
        if (!value.isEmpty()) {
            statements.add(value);
        }
        statement.setLength(0);
    }

    private enum Mode {
        NORMAL,
        SINGLE_QUOTE,
        DOUBLE_QUOTE,
        BACKTICK,
        BRACKET,
        LINE_COMMENT,
        BLOCK_COMMENT
    }
}
