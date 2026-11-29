package com.auralink.exception;

import com.auralink.dto.ApiResponse;
import java.util.HashMap;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.security.authentication.AccountStatusException;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.security.core.AuthenticationException;
import org.springframework.validation.FieldError;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestControllerAdvice;

@RestControllerAdvice
public class GlobalExceptionHandler {
   private static final Logger log = LoggerFactory.getLogger(GlobalExceptionHandler.class);

   @ExceptionHandler(UserAlreadyExistsException.class)
   @ResponseStatus(HttpStatus.CONFLICT)
   public ApiResponse<Void> handleUserAlreadyExistsException(UserAlreadyExistsException ex) {
      log.error("用户已存在异常: {}", ex.getMessage());
      return ApiResponse.error(ex.getMessage());
   }

   @ExceptionHandler(ResourceNotFoundException.class)
   @ResponseStatus(HttpStatus.NOT_FOUND)
   public ApiResponse<Void> handleResourceNotFoundException(ResourceNotFoundException ex) {
      log.error("资源未找到异常: {}", ex.getMessage());
      return ApiResponse.error(ex.getMessage());
   }

   @ExceptionHandler({BadCredentialsException.class, AccountStatusException.class})
   @ResponseStatus(HttpStatus.UNAUTHORIZED)
   public ApiResponse<Void> handleRejectedLogin(AuthenticationException ex) {
      log.error("认证失败: {}", ex.getMessage());
      return ApiResponse.error("用户名或密码错误");
   }

   @ExceptionHandler(MethodArgumentNotValidException.class)
   @ResponseStatus(HttpStatus.BAD_REQUEST)
   public ApiResponse<Map<String, String>> handleMethodArgumentNotValidException(MethodArgumentNotValidException ex) {
      log.error("参数验证失败: {}", ex.getMessage());
      Map<String, String> errors = new HashMap<>();
      ex.getBindingResult().getAllErrors().forEach(error -> {
         String fieldName = ((FieldError)error).getField();
         String errorMessage = error.getDefaultMessage();
         errors.put(fieldName, errorMessage);
      });
      return ApiResponse.<Map<String, String>>builder().success(false).message("参数验证失败").data(errors).build();
   }

   @ExceptionHandler(Exception.class)
   @ResponseStatus(HttpStatus.INTERNAL_SERVER_ERROR)
   public ApiResponse<Void> handleException(Exception ex) {
      log.error("服务器内部错误: type={}", ex.getClass().getSimpleName(), ex);
      return ApiResponse.error("服务器内部错误");
   }
}
