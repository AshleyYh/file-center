package com.filecenter.admin;

import com.filecenter.core.ApiException;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.Before;
import org.junit.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.*;

public class AdminQueriesTest {
    private AdminQueries queries;

    @Before
    public void setUp() {
        JdbcDataSource source = new JdbcDataSource();
        source.setURL("jdbc:h2:mem:admin;MODE=MySQL;DB_CLOSE_DELAY=-1");
        JdbcTemplate jdbc = new JdbcTemplate(source);
        jdbc.execute("DROP ALL OBJECTS");
        new ResourceDatabasePopulator(new ClassPathResource("file-center/mysql.sql")).execute(source);
        queries = new AdminQueries(jdbc);
        for (String project : new String[]{"first", "second"}) {
            jdbc.update("INSERT INTO fc_file_object VALUES(?,?,'primary','internal-key',4294967296,'hash',?,'READY',now())",
                    project, project, project);
            for (String status : new String[]{"BOUND", "UNBOUND", "TRASH"}) {
                jdbc.update("INSERT INTO fc_file VALUES(?,?,?,'u1','audit','case1','p1',?,4294967296,?,now(),now())",
                        project + status, project, project, status.equals("UNBOUND") ? "50%_new.pdf" : "50x-new.pdf", status);
            }
            jdbc.update("INSERT INTO fc_upload_task(id,project_id,request_key,owner_id,scene,business_id,problem_id,"
                            + "file_name,size_bytes,chunk_size,provider,status,created_at,updated_at,expires_at) "
                            + "VALUES(?,?,'key','u1','audit','case1','p1','image.jpg',42,10,'main','VERIFYING',now(),now(),now())",
                    project, project);
            jdbc.update("INSERT INTO fc_download_task(id,project_id,owner_id,scene,business_id,status,total,provider,"
                            + "created_at,updated_at,expires_at) VALUES(?,?,'u1','audit','case1','PENDING',3,'main',now(),now(),now())",
                    project, project);
            jdbc.update("INSERT INTO fc_operation_log VALUES(?,?,'u1','PREVIEW','case1','image.jpg',now())", project, project);
        }
    }

    @Test
    public void separatesTrashAndCountsSharedObjectsOncePerProject() {
        Map<String, Object> overview = queries.overview("first");
        assertEquals(2L, overview.get("fileCount"));
        assertEquals(1L, overview.get("trashCount"));
        assertEquals(1L, overview.get("unboundCount"));
        assertEquals(4294967296L, overview.get("objectBytes"));
        assertEquals(1L, overview.get("uploads"));
        assertEquals(1L, overview.get("packages"));

        Map<String, String> filters = new HashMap<>();
        filters.put("project_id", "second");
        filters.put("size", "1");
        filters.put("page", "2");
        Map<String, Object> page = queries.files("first", filters);
        assertEquals(2L, page.get("total"));
        assertEquals(1, ((List<?>) page.get("items")).size());
        filters.clear();
        filters.put("keyword", "50%_");
        filters.put("scene", "audit");
        filters.put("owner", "u1");
        assertEquals(1L, queries.files("first", filters).get("total"));
        assertEquals(1L, queries.files("first", Collections.singletonMap("status", "TRASH")).get("total"));
        Map<String, String> active = Collections.singletonMap("status", "ACTIVE");
        assertEquals(1L, queries.uploads("first", active).get("total"));
        assertEquals(1L, queries.packages("first", active).get("total"));
        assertEquals(1L, queries.logs("first", Collections.singletonMap("action", "PREVIEW")).get("total"));
    }

    @Test
    public void exposesMetadataOnlyForThisProject() {
        Map<String, Object> detail = queries.detail("first", "firstBOUND");
        assertEquals("primary", detail.get("provider"));
        assertEquals(4294967296L, detail.get("sizeBytes"));
        assertFalse(detail.containsKey("sha256"));
        assertFalse(detail.containsKey("storageKey"));
        try {
            queries.detail("first", "secondBOUND");
            fail("Cross-project file returned");
        } catch (ApiException expected) {
            assertEquals(404, expected.getStatus());
        }
    }
}
