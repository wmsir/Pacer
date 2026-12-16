package com.wmdb.schemacompare;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

/**
 * 比较两份结构，表名、列名、索引名都不区分大小写。
 */
public final class SchemaDiffer {

    private SchemaDiffer() {
    }

    public static SchemaDiff compare(List<SchemaModel.Table> source, List<SchemaModel.Table> target) {
        Map<String, SchemaModel.Table> src = byName(source);
        Map<String, SchemaModel.Table> tgt = byName(target);
        List<SchemaDiff.TableDiff> diffs = new ArrayList<>();
        int same = 0;
        for (Map.Entry<String, SchemaModel.Table> e : src.entrySet()) {
            SchemaModel.Table s = e.getValue();
            SchemaModel.Table t = tgt.get(e.getKey());
            if (t == null) {
                diffs.add(new SchemaDiff.TableDiff(SchemaDiff.ChangeType.ADDED, s.name(), s, null,
                        List.of(), List.of(), false, false));
                continue;
            }
            SchemaDiff.TableDiff d = compareTable(s, t);
            if (d.changeCount() == 0) {
                same++;
            } else {
                diffs.add(d);
            }
        }
        for (Map.Entry<String, SchemaModel.Table> e : tgt.entrySet()) {
            if (!src.containsKey(e.getKey())) {
                SchemaModel.Table t = e.getValue();
                diffs.add(new SchemaDiff.TableDiff(SchemaDiff.ChangeType.REMOVED, t.name(), null, t,
                        List.of(), List.of(), false, false));
            }
        }
        diffs.sort(Comparator.comparing((SchemaDiff.TableDiff d) -> d.type().ordinal())
                .thenComparing(d -> d.table().toLowerCase(Locale.ROOT)));
        return new SchemaDiff(diffs, same);
    }

    static SchemaDiff.TableDiff compareTable(SchemaModel.Table s, SchemaModel.Table t) {
        List<SchemaDiff.ColumnChange> cols = new ArrayList<>();
        String prev = null;
        for (SchemaModel.Column sc : s.columns()) {
            SchemaModel.Column tc = t.column(sc.name());
            if (tc == null) {
                cols.add(new SchemaDiff.ColumnChange(SchemaDiff.ChangeType.ADDED, sc.name(), sc, null, prev, List.of("新增字段")));
            } else if (!sc.sameDefinition(tc)) {
                cols.add(new SchemaDiff.ColumnChange(SchemaDiff.ChangeType.MODIFIED, sc.name(), sc, tc, prev, sc.describeDifferences(tc)));
            }
            prev = sc.name();
        }
        for (SchemaModel.Column tc : t.columns()) {
            if (s.column(tc.name()) == null) {
                cols.add(new SchemaDiff.ColumnChange(SchemaDiff.ChangeType.REMOVED, tc.name(), null, tc, null, List.of("源库没有此字段")));
            }
        }

        List<SchemaDiff.IndexChange> idx = new ArrayList<>();
        for (SchemaModel.Index si : s.indexes()) {
            SchemaModel.Index ti = t.index(si.name());
            if (ti == null) {
                idx.add(new SchemaDiff.IndexChange(SchemaDiff.ChangeType.ADDED, si.name(), si, null));
            } else if (!si.sameDefinition(ti)) {
                idx.add(new SchemaDiff.IndexChange(SchemaDiff.ChangeType.MODIFIED, si.name(), si, ti));
            }
        }
        for (SchemaModel.Index ti : t.indexes()) {
            if (s.index(ti.name()) == null) {
                idx.add(new SchemaDiff.IndexChange(SchemaDiff.ChangeType.REMOVED, ti.name(), null, ti));
            }
        }

        boolean pkChanged = !SchemaModel.lower(s.primaryKey()).equals(SchemaModel.lower(t.primaryKey()));
        boolean commentChanged = !Objects.equals(SchemaModel.blankToNull(s.comment()), SchemaModel.blankToNull(t.comment()));
        return new SchemaDiff.TableDiff(SchemaDiff.ChangeType.MODIFIED, s.name(), s, t, cols, idx, pkChanged, commentChanged);
    }

    private static Map<String, SchemaModel.Table> byName(List<SchemaModel.Table> tables) {
        Map<String, SchemaModel.Table> m = new LinkedHashMap<>();
        for (SchemaModel.Table t : tables) {
            m.put(t.name().toLowerCase(Locale.ROOT), t);
        }
        return m;
    }
}
