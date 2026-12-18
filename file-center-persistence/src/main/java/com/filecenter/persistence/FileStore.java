package com.filecenter.persistence;

import com.filecenter.core.ApiException;
import com.filecenter.core.FileSupport;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

/** One connection/transaction manager for task rows, part confirmations and business binds. */
public final class FileStore {
    public final JdbcTemplate jdbc;
    public final String project;
    private final TransactionTemplate transactions;
    private final boolean logging;

    public FileStore(JdbcTemplate jdbc, TransactionTemplate transactions, String project, boolean logging) {
        this.jdbc = jdbc;
        this.transactions = transactions;
        this.project = project;
        this.logging = logging;
    }

    public <T> T tx(Supplier<T> work) {
        return transactions.execute(status -> work.get());
    }

    /** PostgreSQL aborts a transaction after a unique violation. Isolate a concurrent insert with a savepoint. */
    public void nested(Runnable work) {
        TransactionTemplate nested = new TransactionTemplate(transactions.getTransactionManager());
        nested.setPropagationBehavior(TransactionDefinition.PROPAGATION_NESTED);
        nested.execute(status -> {
            work.run();
            return null;
        });
    }

    public Map<String, Object> find(String sql, Object... args) {
        List<Map<String, Object>> rows = jdbc.queryForList(sql, args);
        return rows.isEmpty() ? null : rows.get(0);
    }

    public Map<String, Object> row(String table, String id, boolean lock) {
        Map<String, Object> item = find("SELECT * FROM " + table + " WHERE project_id=? AND id=?" +
                (lock ? " FOR UPDATE" : ""), project, id);
        if (item == null) {
            throw new ApiException(404, "文件或任务不存在");
        }
        return item;
    }

    public void log(String actor, String action, String id, String detail) {
        if (logging) {
            jdbc.update("INSERT INTO fc_operation_log(id,project_id,owner_id,action,target_id,detail,created_at) " +
                    "VALUES (?,?,?,?,?,?,CURRENT_TIMESTAMP)", FileSupport.id(), project, actor, action, id, detail);
        }
    }

    public static String text(Map<String, Object> row, String column) {
        Object value = row.get(column);
        return value == null ? "" : value.toString();
    }

    public static long number(Map<String, Object> row, String column) {
        return ((Number) row.get(column)).longValue();
    }
}
