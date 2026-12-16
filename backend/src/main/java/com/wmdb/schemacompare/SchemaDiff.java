package com.wmdb.schemacompare;

import java.util.ArrayList;
import java.util.List;

/**
 * 源库与目标库的结构差异：要让「目标」与「源」一致需要做的改动。
 */
public record SchemaDiff(List<TableDiff> tables, int sameTables) {

    public enum ChangeType { ADDED, REMOVED, MODIFIED }

    public record ColumnChange(ChangeType type, String column, SchemaModel.Column source,
                               SchemaModel.Column target, String afterColumn, List<String> details) {
    }

    public record IndexChange(ChangeType type, String index, SchemaModel.Index source, SchemaModel.Index target) {
    }

    /**
     * @param type      ADDED 表示只在源库存在（目标需新建）；REMOVED 表示只在目标库存在；MODIFIED 表示两边都有但结构不同
     * @param pkChanged 主键列不同；此时 sourcePk / targetPk 分别为两边主键
     */
    public record TableDiff(ChangeType type, String table, SchemaModel.Table source, SchemaModel.Table target,
                            List<ColumnChange> columns, List<IndexChange> indexes,
                            boolean pkChanged, boolean commentChanged) {

        public int changeCount() {
            return columns.size() + indexes.size() + (pkChanged ? 1 : 0) + (commentChanged ? 1 : 0);
        }
    }

    public Summary summary() {
        int added = 0;
        int removed = 0;
        int modified = 0;
        for (TableDiff t : tables) {
            switch (t.type()) {
                case ADDED -> added++;
                case REMOVED -> removed++;
                case MODIFIED -> modified++;
            }
        }
        return new Summary(added, removed, modified, sameTables);
    }

    public record Summary(int addedTables, int removedTables, int modifiedTables, int sameTables) {
    }

    public static SchemaDiff empty() {
        return new SchemaDiff(new ArrayList<>(), 0);
    }
}
