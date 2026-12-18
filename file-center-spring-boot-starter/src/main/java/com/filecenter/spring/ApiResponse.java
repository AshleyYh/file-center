package com.filecenter.spring;

public final class ApiResponse {
    public final int code;
    public final String message;
    public final Object data;

    ApiResponse(int code, String message, Object data) {
        this.code = code;
        this.message = message;
        this.data = data;
    }

    public static ApiResponse ok(Object data) {
        return new ApiResponse(0, "成功", data);
    }

    public int getCode() { return code; }
    public String getMessage() { return message; }
    public Object getData() { return data; }
}
