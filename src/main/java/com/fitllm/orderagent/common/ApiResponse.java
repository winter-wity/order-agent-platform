package com.fitllm.orderagent.common;

/**
 * 统一的接口返回格式，方便前端、Postman、以及后续的 AI 工具统一解析。
 *
 * @param <T> 具体业务数据的类型
 */
public class ApiResponse<T> {

    /** 状态码：200 表示成功，400 表示参数错误，500 表示系统异常 */
    private int code;

    /** 提示信息 */
    private String message;

    /** 返回的数据内容 */
    private T data;

    public ApiResponse() {
    }

    public ApiResponse(int code, String message, T data) {
        this.code = code;
        this.message = message;
        this.data = data;
    }

    public static <T> ApiResponse<T> success(T data) {
        return new ApiResponse<>(200, "success", data);
    }

    public static <T> ApiResponse<T> badRequest(String message) {
        return new ApiResponse<>(400, message, null);
    }

    public static <T> ApiResponse<T> serverError(String message) {
        return new ApiResponse<>(500, message, null);
    }

    public int getCode() {
        return code;
    }

    public void setCode(int code) {
        this.code = code;
    }

    public String getMessage() {
        return message;
    }

    public void setMessage(String message) {
        this.message = message;
    }

    public T getData() {
        return data;
    }

    public void setData(T data) {
        this.data = data;
    }
}
