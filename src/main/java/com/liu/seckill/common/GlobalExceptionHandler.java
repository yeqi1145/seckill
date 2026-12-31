package com.liu.seckill.common;

import lombok.extern.slf4j.Slf4j;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;

/** 兜住所有没被业务代码处理的异常，不把堆栈和内部报错直接甩给前端 */
@Slf4j
@RestControllerAdvice
public class GlobalExceptionHandler {

    /** 参数缺失、类型不对、业务代码里主动抛的 IllegalArgumentException：都算调用方传得不对 */
    @ExceptionHandler({IllegalArgumentException.class, MissingServletRequestParameterException.class,
            MethodArgumentTypeMismatchException.class})
    public Result<String> handleBadRequest(Exception e) {
        log.warn("参数不合法: {}", e.getMessage());
        return Result.fail(400, "参数不合法");
    }

    @ExceptionHandler(Exception.class)
    public Result<String> handleException(Exception e) {
        log.error("未处理异常", e);
        return Result.fail(500, "系统繁忙，请稍后再试");
    }
}
