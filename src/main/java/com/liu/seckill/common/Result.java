package com.liu.seckill.common;

/**
 * 统一返回体：code = 0 表示请求被正常处理（data 里是业务结果文案），非 0 表示被拒绝或出错了。
 * 约定：400 参数不合法 / 401 未登录 / 403 没权限 / 429 限流 / 500 服务端异常。
 */
public record Result<T>(int code, String message, T data) {

    public static <T> Result<T> ok(T data) {
        return new Result<>(0, "success", data);
    }

    public static <T> Result<T> fail(int code, String message) {
        return new Result<>(code, message, null);
    }
}
