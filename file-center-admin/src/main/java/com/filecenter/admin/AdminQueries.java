package com.filecenter.admin;

import com.filecenter.core.ApiException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.JdbcUtils;

import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** Project-scoped reporting. All lifecycle changes go through FileCenter. */
final class AdminQueries {
    private static final DateTimeFormatter DATE_TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    private static final String FILE_COLUMNS = "f.id, f.file_name, f.size_bytes, f.status, f.owner_id, "
            + "f.scene, f.business_id, f.problem_id, f.created_at, f.updated_at";
    private static final String TASK_COLUMNS = "id, owner_id, scene, business_id, status, size_bytes, "
            + "error, created_at, updated_at, expires_at";
    private static final String UPLOAD_ACTIVE = "status IN ('UPLOADING','VERIFYING')";
    private static final String PACKAGE_ACTIVE = "status IN ('PENDING','RUNNING')";
    private final JdbcTemplate jdbc;

    AdminQueries(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    Map<String, Object> overview(String project) {
        Map<String, Object> summary = jdbc.queryForObject(
                "SELECT count(case when status <> 'TRASH' then 1 end) as file_count, "
                        + "count(case when status = 'UNBOUND' then 1 end) as unbound_count, "
                        + "count(case when status = 'TRASH' then 1 end) as trash_count "
                        + "FROM fc_file WHERE project_id = ?", AdminQueries::row, project);
        summary.put("project", project);
        summary.put("objectBytes", jdbc.queryForObject(
                "SELECT coalesce(sum(size_bytes), 0) FROM fc_file_object WHERE project_id = ? AND status = 'READY'",
                Long.class, project));
        summary.put("uploads", jdbc.queryForObject(
                "SELECT count(*) FROM fc_upload_task WHERE project_id = ? AND " + UPLOAD_ACTIVE,
                Long.class, project));
        summary.put("packages", jdbc.queryForObject(
                "SELECT count(*) FROM fc_download_task WHERE project_id = ? AND " + PACKAGE_ACTIVE,
                Long.class, project));
        return summary;
    }

    Map<String, Object> files(String project, Map<String, String> filters) {
        PageQuery query = new PageQuery("fc_file f", project, filters);
        if (query.value("status").isEmpty()) {
            query.where.append(" AND status <> 'TRASH'");
        }
        query.equal("status", "status");
        query.equal("scene", "scene");
        query.search("id", "file_name", "business_id", "problem_id");
        return query.fetch(FILE_COLUMNS);
    }

    Map<String, Object> detail(String project, String id) {
        List<Map<String, Object>> rows = jdbc.query("SELECT " + FILE_COLUMNS
                + ", o.provider, o.status as object_status FROM fc_file f LEFT JOIN fc_file_object o "
                + "ON o.id = f.object_id AND o.project_id = f.project_id WHERE f.project_id = ? AND f.id = ?",
                AdminQueries::row, project, id);
        if (rows.isEmpty()) {
            throw new ApiException(404, "文件不存在或已清理");
        }
        return rows.get(0);
    }

    Map<String, Object> uploads(String project, Map<String, String> filters) {
        PageQuery query = new PageQuery("fc_upload_task", project, filters);
        query.taskFilter(UPLOAD_ACTIVE);
        query.search("id", "file_name", "file_id", "business_id", "problem_id");
        return query.fetch(TASK_COLUMNS + ", file_name, file_id, problem_id, chunk_size, confirmed_offset, instant_hit");
    }

    Map<String, Object> packages(String project, Map<String, String> filters) {
        PageQuery query = new PageQuery("fc_download_task", project, filters);
        query.taskFilter(PACKAGE_ACTIVE);
        query.search("id", "business_id");
        return query.fetch(TASK_COLUMNS + ", total, processed");
    }

    Map<String, Object> logs(String project, Map<String, String> filters) {
        PageQuery query = new PageQuery("fc_operation_log", project, filters);
        query.equal("action", "action");
        query.search("target_id");
        return query.fetch("id, owner_id, action, target_id, created_at, detail");
    }

    // Keep names and timestamps stable across databases with different identifier casing.
    private static Map<String, Object> row(ResultSet rs, int rowNumber) throws SQLException {
        Map<String, Object> result = new LinkedHashMap<>();
        ResultSetMetaData columns = rs.getMetaData();
        for (int i = 1; i <= columns.getColumnCount(); i++) {
            String column = columns.getColumnLabel(i).toLowerCase(Locale.ROOT);
            Object value = JdbcUtils.getResultSetValue(rs, i);
            if (value != null && column.endsWith("_at")) {
                value = rs.getTimestamp(i).toLocalDateTime().format(DATE_TIME);
            }
            result.put(JdbcUtils.convertUnderscoreNameToPropertyName(column), value);
        }
        return result;
    }

    // Only column and table names declared above are interpolated. Filters are bound parameters.
    private final class PageQuery {
        private final StringBuilder where;
        private final List<Object> args = new ArrayList<>();
        private final Map<String, String> filters;

        PageQuery(String table, String project, Map<String, String> filters) {
            this.filters = filters;
            where = new StringBuilder(" FROM ").append(table).append(" WHERE project_id = ?");
            args.add(project);
            equal("owner_id", "owner");
        }

        String value(String name) {
            String text = filters.getOrDefault(name, "").trim();
            if (text.length() > 256) {
                throw new ApiException(400, "筛选条件过长");
            }
            return text;
        }

        void equal(String column, String parameter) {
            String text = value(parameter);
            if (!text.isEmpty()) {
                where.append(" AND ").append(column).append(" = ?");
                args.add(text);
            }
        }

        void taskFilter(String activeCondition) {
            if ("ACTIVE".equals(value("status"))) {
                where.append(" AND ").append(activeCondition);
            } else {
                equal("status", "status");
            }
            equal("scene", "scene");
        }

        void search(String... columns) {
            String text = value("keyword");
            if (text.isEmpty()) {
                return;
            }
            String pattern = "%" + text.replace("!", "!!").replace("%", "!%").replace("_", "!_") + "%";
            String separator = " AND (";
            for (String column : columns) {
                where.append(separator).append("lower(").append(column).append(") LIKE lower(?) ESCAPE '!'");
                args.add(pattern);
                separator = " OR ";
            }
            where.append(")");
        }

        Map<String, Object> fetch(String columns) {
            int page = positiveNumber("page", 1);
            int size = Math.min(100, positiveNumber("size", 20));
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("total", jdbc.queryForObject("SELECT count(*)" + where, Long.class, args.toArray()));
            args.add(size);
            args.add((page - 1L) * size);
            result.put("items", jdbc.query("SELECT " + columns + where + " ORDER BY created_at DESC, id DESC LIMIT ? OFFSET ?",
                    AdminQueries::row, args.toArray()));
            return result;
        }

        private int positiveNumber(String name, int fallback) {
            try {
                return Math.max(1, Integer.parseInt(filters.getOrDefault(name, String.valueOf(fallback))));
            } catch (NumberFormatException e) {
                throw new ApiException(400, "分页参数无效");
            }
        }
    }
}
