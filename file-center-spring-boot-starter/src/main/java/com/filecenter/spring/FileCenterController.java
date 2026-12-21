package com.filecenter.spring;

import com.filecenter.core.ApiException;
import com.filecenter.core.FilePermissionProvider.Action;
import com.filecenter.core.FileSupport;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.List;
import java.util.Map;

import static com.filecenter.spring.UploadRequest.required;

@RestController
@RequestMapping("${file-center.api-prefix:/web/file-center}")
public class FileCenterController {
    private final FileCenter center;

    public FileCenterController(FileCenter center) {
        this.center = center;
    }

    @GetMapping("/config")
    public ApiResponse config() {
        center.access.user();
        return ApiResponse.ok(center.clientConfig());
    }

    private ApiResponse uploadResult(Map<String, Object> task) {
        return "COMPLETED".equals(task.get("status")) ? new ApiResponse(0, "文件上传成功", task) : ApiResponse.ok(task);
    }

    @PostMapping("/upload")
    public ApiResponse upload(@RequestParam("file") MultipartFile file, @RequestParam("scene") String scene,
                              @RequestParam("businessId") String businessId,
                              @RequestParam(value = "problemId", defaultValue = "") String problemId,
                              @RequestParam(value = "requestId", required = false) String requestId,
                              @RequestParam(value = "fileName", required = false) String fileName,
                              @RequestParam(value = "sha256", required = false) String sha256) {
        if (file.getSize() > center.access.settings.threshold) {
            throw new ApiException(413, "请使用分片上传");
        }
        UploadRequest request = new UploadRequest();
        request.scene = scene;
        request.businessId = businessId;
        request.problemId = problemId;
        request.requestId = requestId == null ? FileSupport.id() : requestId;
        request.fileName = fileName == null ? file.getOriginalFilename() : fileName;
        request.size = file.getSize();
        request.sha256 = sha256;
        Map<String, Object> task = center.uploads.init(request);
        if ("UPLOADING".equals(task.get("status"))) {
            String id = (String) task.get("uploadId");
            center.uploads.part(id, 1, file, sha256);
            task = center.uploads.complete(id);
        }
        return uploadResult(task);
    }

    @PostMapping("/uploads/init")
    public ApiResponse init(@RequestBody UploadRequest request) {
        return uploadResult(center.uploads.init(request));
    }

    @GetMapping("/uploads/{id}")
    public ApiResponse status(@PathVariable("id") String id) {
        return uploadResult(center.uploads.status(id));
    }

    @PostMapping("/uploads/{id}/parts/{number}")
    public ApiResponse part(@PathVariable("id") String id, @PathVariable("number") int number,
                            @RequestParam("file") MultipartFile file,
                            @RequestParam(value = "sha256", required = false) String sha256) {
        return uploadResult(center.uploads.part(id, number, file, sha256));
    }

    @PostMapping("/uploads/{id}/staged-parts/{number}")
    public ApiResponse stagedPart(@PathVariable("id") String id, @PathVariable("number") int number,
                                  @RequestParam("file") MultipartFile file,
                                  @RequestParam(value = "sha256", required = false) String sha256) {
        return uploadResult(center.uploads.stagedPart(id, number, file, sha256));
    }

    @PostMapping("/uploads/{id}/parts")
    public ApiResponse parts(@PathVariable("id") String id,
                             @RequestParam("startNumber") int startNumber,
                             @RequestParam("files") List<MultipartFile> files) {
        return uploadResult(center.uploads.parts(id, startNumber, files));
    }

    @PostMapping("/uploads/{id}/complete")
    public ApiResponse complete(@PathVariable("id") String id) {
        return uploadResult(center.uploads.complete(id));
    }

    @DeleteMapping("/uploads/{id}")
    public ApiResponse cancel(@PathVariable("id") String id) {
        center.uploads.cancel(id, false);
        return ApiResponse.ok(null);
    }

    @GetMapping("/{id}")
    public ApiResponse file(@PathVariable("id") String id) {
        return ApiResponse.ok(UploadService.fileInfo(center.content.authorizedFile(id, Action.PREVIEW)));
    }

    @PostMapping("/access-ticket")
    public ApiResponse ticket(@RequestBody Map<String, String> body) {
        String scene = required(body.get("scene"), 48);
        String business = required(body.get("businessId"), 96);
        String problem = body.get("problemId") == null ? "" : body.get("problemId");
        String reference = required(body.get("fileUrl"), 512);
        if ("download".equals(body.get("purpose")) && "AUTO".equals(body.get("mode"))) {
            return ApiResponse.ok(center.packages.downloadFile(scene, business, problem, reference));
        }
        return ApiResponse.ok(center.content.ticket(scene, business, problem, reference, body.get("purpose")));
    }

    @GetMapping("/content/{token}")
    public void redeem(@PathVariable("token") String token, HttpServletRequest request, HttpServletResponse response) throws IOException {
        center.content.redeem(token, center.packages, request, response);
    }

    @GetMapping("/{id}/preview")
    public void preview(@PathVariable("id") String id, HttpServletRequest request, HttpServletResponse response) throws IOException {
        center.content.direct(id, Action.PREVIEW, request, response);
    }

    @GetMapping("/{id}/download")
    public void download(@PathVariable("id") String id, HttpServletRequest request, HttpServletResponse response) throws IOException {
        center.content.direct(id, Action.DOWNLOAD, request, response);
    }

    @PostMapping("/packages")
    public ApiResponse createPackage(@RequestBody Map<String, String> body) {
        return ApiResponse.ok(center.packages.create(required(body.get("scene"), 48),
                required(body.get("businessId"), 96), body.get("mode")));
    }

    @GetMapping("/packages")
    public ApiResponse packages(@RequestParam(value = "page", defaultValue = "1") int page,
                                @RequestParam(value = "size", defaultValue = "20") int size,
                                @RequestParam(value = "status", defaultValue = "") String status) {
        return ApiResponse.ok(center.packages.list(page, size, status));
    }

    @GetMapping("/packages/{id}")
    public ApiResponse packageStatus(@PathVariable("id") String id) {
        return ApiResponse.ok(center.packages.status(id));
    }

    @DeleteMapping("/packages/{id}")
    public ApiResponse cancelPackage(@PathVariable("id") String id) {
        center.packages.cancel(id, false);
        return ApiResponse.ok(null);
    }

    @PostMapping("/packages/{id}/access-ticket")
    public ApiResponse packageTicket(@PathVariable("id") String id) {
        return ApiResponse.ok(center.packages.ticket(id));
    }

    @PostMapping("/packages/{id}/retry")
    public ApiResponse retryDownload(@PathVariable("id") String id) {
        return ApiResponse.ok(center.packages.retryFile(id));
    }

    @GetMapping("/packages/{id}/download")
    public void downloadPackage(@PathVariable("id") String id, HttpServletRequest request, HttpServletResponse response) throws IOException {
        center.packages.download(id, false, request, response);
    }
}
