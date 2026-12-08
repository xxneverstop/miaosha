package com.imooc.miaoshaproject.controller;

import com.imooc.miaoshaproject.error.BusinessException;
import com.imooc.miaoshaproject.error.EmBusinessError;
import com.imooc.miaoshaproject.response.CommonReturnType;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.bind.ServletRequestBindingException;
import org.springframework.web.bind.annotation.ControllerAdvice;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.ResponseBody;
import org.springframework.web.servlet.NoHandlerFoundException;

import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;
import java.util.HashMap;
import java.util.Map;

/**
 * 全局异常处理器，将控制器抛出的异常统一转换为 CommonReturnType 的 fail 响应。
 *
 * 限流、队列繁忙、参数校验等可预期业务拒绝只记录轻量日志，不再打印完整堆栈，
 * 避免高并发拒绝流量打满 CPU 与日志 IO；仅未知系统异常记录完整堆栈用于排查。
 */
@ControllerAdvice
public class GlobalExceptionHandler {

    private static final Logger LOGGER = LoggerFactory.getLogger(GlobalExceptionHandler.class);

    /**
     * 拦截控制器异常并映射为统一的业务错误码和提示信息。
     *
     * @param httpServletRequest 当前请求
     * @param httpServletResponse 当前响应
     * @param ex 捕获到的异常
     * @return status=fail 的通用响应
     */
    @ExceptionHandler(Exception.class)
    @ResponseBody
    public CommonReturnType doError(HttpServletRequest httpServletRequest,
                                    HttpServletResponse httpServletResponse,
                                    Exception ex) {
        Map<String, Object> responseData = new HashMap<>();
        if (ex instanceof BusinessException) {
            BusinessException businessException = (BusinessException) ex;
            LOGGER.warn("业务请求被拒绝: uri={}, errCode={}, errMsg={}",
                    httpServletRequest == null ? "" : httpServletRequest.getRequestURI(),
                    businessException.getErrCode(), businessException.getErrMsg());
            responseData.put("errCode", businessException.getErrCode());
            responseData.put("errMsg", businessException.getErrMsg());
        } else if (ex instanceof ServletRequestBindingException) {
            LOGGER.warn("请求参数绑定失败: uri={}, message={}",
                    httpServletRequest == null ? "" : httpServletRequest.getRequestURI(), ex.getMessage());
            responseData.put("errCode", EmBusinessError.PARAMETER_VALIDATION_ERROR.getErrCode());
            responseData.put("errMsg", "请求参数缺失或格式不正确");
        } else if (ex instanceof NoHandlerFoundException) {
            LOGGER.warn("未找到请求路径: uri={}",
                    httpServletRequest == null ? "" : httpServletRequest.getRequestURI());
            responseData.put("errCode", EmBusinessError.UNKNOWN_ERROR.getErrCode());
            responseData.put("errMsg", "没有找到对应的访问路径");
        } else {
            LOGGER.error("未捕获的系统异常: uri={}",
                    httpServletRequest == null ? "" : httpServletRequest.getRequestURI(), ex);
            responseData.put("errCode", EmBusinessError.UNKNOWN_ERROR.getErrCode());
            responseData.put("errMsg", EmBusinessError.UNKNOWN_ERROR.getErrMsg());
        }
        return CommonReturnType.create(responseData, "fail");
    }
}
