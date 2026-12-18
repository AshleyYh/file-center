package com.filecenter.spring;

import com.filecenter.core.ApiException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.ServletRequestBindingException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.multipart.MaxUploadSizeExceededException;
import org.springframework.web.multipart.support.MissingServletRequestPartException;

import javax.servlet.http.HttpServletResponse;

@Order(Ordered.HIGHEST_PRECEDENCE)
@RestControllerAdvice(basePackages = "com.filecenter")
public class FileCenterErrors {
    private static final Logger log = LoggerFactory.getLogger(FileCenterErrors.class);

    @ExceptionHandler(Exception.class)
    public ApiResponse handle(Exception e, HttpServletResponse response) throws Exception {
        if (response.isCommitted()) {
            throw e;
        }
        if (response.containsHeader("Content-Disposition")) {
            response.reset();
        }
        int status = 503;
        String message = "文件服务暂时不可用，请稍后重试";
        if (e instanceof ApiException) {
            status = ((ApiException) e).getStatus();
            message = e.getMessage();
        } else if (e instanceof MaxUploadSizeExceededException) {
            status = 413;
            message = "上传内容过大";
        } else if (e instanceof ServletRequestBindingException || e instanceof HttpMessageNotReadableException
                || e instanceof MethodArgumentTypeMismatchException || e instanceof MissingServletRequestPartException) {
            status = 400;
            message = "文件请求参数错误";
        } else {
            log.error("File Center request failed", e);
        }
        response.setStatus(status);
        return new ApiResponse(status, message, null);
    }
}
