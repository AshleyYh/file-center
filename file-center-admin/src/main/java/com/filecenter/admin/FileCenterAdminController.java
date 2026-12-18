package com.filecenter.admin;

import com.filecenter.core.ApiException;
import com.filecenter.spring.ApiResponse;
import com.filecenter.spring.FileCenter;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

@RestController
@ConditionalOnProperty(prefix = "file-center.admin", name = "enabled", havingValue = "true")
@RequestMapping("${file-center.api-prefix:/web/file-center}/admin")
public class FileCenterAdminController {
    private final FileCenter center;
    private final AdminQueries queries;

    public FileCenterAdminController(FileCenter center, @Qualifier("fileCenterJdbcTemplate") JdbcTemplate jdbc) {
        this.center = center;
        this.queries = new AdminQueries(jdbc);
    }

    @GetMapping("/overview")
    public ApiResponse overview() {
        center.requireAdmin();
        return ApiResponse.ok(queries.overview(center.project()));
    }

    @GetMapping("/files")
    public ApiResponse files(@RequestParam Map<String, String> filters) {
        center.requireAdmin();
        return ApiResponse.ok(queries.files(center.project(), filters));
    }

    @GetMapping("/files/{id}")
    public ApiResponse detail(@PathVariable("id") String id) {
        center.requireAdmin();
        return ApiResponse.ok(queries.detail(center.project(), id));
    }

    @PostMapping("/files/{id}/ticket")
    public ApiResponse ticket(@PathVariable("id") String id, @RequestParam("purpose") String purpose) {
        center.requireAdmin();
        if (!"download".equals(purpose) && !"preview".equals(purpose)) {
            throw new ApiException(400, "请选择下载或预览");
        }
        return ApiResponse.ok(center.adminTicket(id, purpose));
    }

    @PostMapping("/files/{id}/trash")
    public ApiResponse trash(@PathVariable("id") String id) {
        center.requireAdmin();
        center.trash(id);
        return ApiResponse.ok(null);
    }

    @PostMapping("/files/{id}/restore")
    public ApiResponse restore(@PathVariable("id") String id) {
        center.requireAdmin();
        center.restore(id);
        return ApiResponse.ok(null);
    }

    @GetMapping("/uploads")
    public ApiResponse uploads(@RequestParam Map<String, String> filters) {
        center.requireAdmin();
        return ApiResponse.ok(queries.uploads(center.project(), filters));
    }

    @PostMapping("/uploads/{id}/cancel")
    public ApiResponse cancelUpload(@PathVariable("id") String id) {
        center.requireAdmin();
        center.cancelUploadAsAdmin(id);
        return ApiResponse.ok(null);
    }

    @GetMapping("/packages")
    public ApiResponse packages(@RequestParam Map<String, String> filters) {
        center.requireAdmin();
        return ApiResponse.ok(queries.packages(center.project(), filters));
    }

    @PostMapping("/packages/{id}/cancel")
    public ApiResponse cancelPackage(@PathVariable("id") String id) {
        center.requireAdmin();
        center.cancelPackageAsAdmin(id);
        return ApiResponse.ok(null);
    }

    @GetMapping("/logs")
    public ApiResponse logs(@RequestParam Map<String, String> filters) {
        center.requireAdmin();
        return ApiResponse.ok(queries.logs(center.project(), filters));
    }

    @GetMapping("/storage")
    public ApiResponse storage() {
        center.requireAdmin();
        return ApiResponse.ok(center.storageStatus());
    }

    @GetMapping("/config")
    public ApiResponse config() {
        center.requireAdmin();
        return ApiResponse.ok(center.config());
    }

    @PostMapping("/cleanup")
    public ApiResponse cleanup() {
        center.requireAdmin();
        center.cleanup();
        return ApiResponse.ok(null);
    }
}
