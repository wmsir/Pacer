package com.wmdb.service;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.wmdb.exception.BusinessException;
import com.wmdb.mapper.QueryAuditLogMapper;
import com.wmdb.mapper.SavedQueryMapper;
import com.wmdb.model.QueryAuditLog;
import com.wmdb.model.SavedQuery;
import com.wmdb.model.SysUser;
import jakarta.annotation.PostConstruct;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 查询台：收藏 SQL 与“我的查询记录”。所有版本可用。
 * <p>
 * 收藏只属于本人；查询记录取自服务端审计日志里本人的记录，
 * 因此普通开发也能找回自己在其他电脑或浏览器上执行过的 SQL，而看不到别人的。
 * </p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class SavedQueryService {

    static final int MAX_PER_USER = 200;
    static final int MAX_TITLE = 100;
    static final int MAX_SQL = 200_000;
    static final int MAX_HISTORY_PAGE = 100;

    private final SavedQueryMapper savedQueryMapper;
    private final QueryAuditLogMapper queryAuditLogMapper;
    private final JdbcTemplate jdbcTemplate;

    @PostConstruct
    public void initTable() {
        try {
            jdbcTemplate.execute("CREATE TABLE IF NOT EXISTS saved_query (" +
                    "id bigint NOT NULL AUTO_INCREMENT PRIMARY KEY, " +
                    "tenant_id varchar(50) DEFAULT '1', " +
                    "user_id bigint NOT NULL, " +
                    "title varchar(100) NOT NULL, " +
                    "sql_text mediumtext NOT NULL, " +
                    "instance_id bigint, " +
                    "db_name varchar(100), " +
                    "create_time datetime, " +
                    "update_time datetime, " +
                    "KEY idx_saved_query_user (tenant_id, user_id)" +
                    ") ENGINE=InnoDB DEFAULT CHARSET=utf8mb4");
        } catch (Exception e) {
            log.warn("初始化 saved_query 表提示：{}", e.getMessage());
        }
    }

    public List<SavedQuery> list(SysUser user, String keyword) {
        QueryWrapper<SavedQuery> qw = new QueryWrapper<SavedQuery>().eq("user_id", requireUserId(user));
        if (keyword != null && !keyword.isBlank()) {
            String kw = keyword.trim();
            qw.and(w -> w.like("title", kw).or().like("sql_text", kw));
        }
        qw.orderByDesc("update_time").orderByDesc("id").last("LIMIT " + MAX_PER_USER);
        return savedQueryMapper.selectList(qw);
    }

    public SavedQuery create(SysUser user, String title, String sqlText, Long instanceId, String dbName) {
        Long userId = requireUserId(user);
        Long count = savedQueryMapper.selectCount(new QueryWrapper<SavedQuery>().eq("user_id", userId));
        if (count != null && count >= MAX_PER_USER) {
            throw new BusinessException("A0400", "收藏最多 " + MAX_PER_USER + " 条，请先删除不用的");
        }
        SavedQuery q = new SavedQuery();
        q.setUserId(userId);
        apply(q, title, sqlText, instanceId, dbName);
        Date now = new Date();
        q.setCreateTime(now);
        q.setUpdateTime(now);
        savedQueryMapper.insert(q);
        return q;
    }

    public SavedQuery update(SysUser user, Long id, String title, String sqlText, Long instanceId, String dbName) {
        SavedQuery q = requireOwned(user, id);
        apply(q, title, sqlText, instanceId, dbName);
        q.setUpdateTime(new Date());
        savedQueryMapper.updateById(q);
        return q;
    }

    public void delete(SysUser user, Long id) {
        SavedQuery q = requireOwned(user, id);
        savedQueryMapper.deleteById(q.getId());
    }

    /**
     * 本人在服务端留下的查询记录（成功与失败都有），按时间倒序分页。
     */
    public Map<String, Object> myHistory(SysUser user, String keyword, int page, int size) {
        Long userId = requireUserId(user);
        int currentPage = Math.max(1, page);
        int pageSize = Math.max(1, Math.min(size, MAX_HISTORY_PAGE));
        QueryWrapper<QueryAuditLog> qw = new QueryWrapper<QueryAuditLog>().eq("user_id", userId);
        if (keyword != null && !keyword.isBlank()) {
            String kw = keyword.trim();
            qw.and(w -> w.like("sql_text", kw).or().like("instance_name", kw).or().like("db_name", kw));
        }
        Long total = queryAuditLogMapper.selectCount(qw);
        qw.select("id", "instance_id", "instance_name", "db_name", "op_type", "sql_text", "cost_ms",
                "result_rows", "status", "error_msg", "create_time");
        qw.orderByDesc("id").last("LIMIT " + pageSize + " OFFSET " + ((long) (currentPage - 1) * pageSize));
        List<QueryAuditLog> records = queryAuditLogMapper.selectList(qw);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("records", records != null ? records : new ArrayList<>());
        out.put("total", total != null ? total : 0);
        out.put("page", currentPage);
        out.put("size", pageSize);
        return out;
    }

    private SavedQuery requireOwned(SysUser user, Long id) {
        Long userId = requireUserId(user);
        SavedQuery q = id == null ? null : savedQueryMapper.selectById(id);
        if (q == null || !userId.equals(q.getUserId())) {
            throw new BusinessException("A0404", "收藏不存在或已被删除");
        }
        return q;
    }

    private static Long requireUserId(SysUser user) {
        if (user == null || user.getId() == null) {
            throw new BusinessException("A0220", "未登录或登录凭据已过期");
        }
        return user.getId();
    }

    static void apply(SavedQuery q, String title, String sqlText, Long instanceId, String dbName) {
        String sql = sqlText == null ? "" : sqlText.trim();
        if (sql.isEmpty()) {
            throw new BusinessException("A0400", "SQL 不能为空");
        }
        if (sql.length() > MAX_SQL) {
            throw new BusinessException("A0400", "SQL 过长，收藏最多 " + MAX_SQL + " 个字符");
        }
        String t = title == null ? "" : title.trim();
        if (t.isEmpty()) {
            t = defaultTitle(sql);
        }
        if (t.length() > MAX_TITLE) {
            t = t.substring(0, MAX_TITLE);
        }
        q.setTitle(t);
        q.setSqlText(sql);
        q.setInstanceId(instanceId);
        q.setDbName(dbName == null || dbName.isBlank() ? null : dbName.trim());
    }

    /** 没起名字时取 SQL 开头（多行压成一行、截断到 60 字） */
    static String defaultTitle(String sql) {
        String oneLine = sql.replaceAll("\\s+", " ").trim();
        return oneLine.length() > 60 ? oneLine.substring(0, 60) + "…" : oneLine;
    }
}
