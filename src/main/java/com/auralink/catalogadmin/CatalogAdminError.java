package com.auralink.catalogadmin;

import com.auralink.api.v1.error.ApiErrorCode;
import com.auralink.api.v1.error.ApiV1Exception;
import org.springframework.http.HttpStatus;

final class CatalogAdminError {
   private CatalogAdminError() {}

   static ApiV1Exception invalid(String message) {
      return new ApiV1Exception(HttpStatus.BAD_REQUEST, ApiErrorCode.VALIDATION_ERROR, message);
   }

   static ApiV1Exception conflict(String message) {
      return new ApiV1Exception(HttpStatus.CONFLICT, ApiErrorCode.CONFLICT, message);
   }

   static ApiV1Exception missing(String message) {
      return new ApiV1Exception(HttpStatus.NOT_FOUND, ApiErrorCode.NOT_FOUND, message);
   }

   static ApiV1Exception forbidden() {
      return new ApiV1Exception(HttpStatus.FORBIDDEN, ApiErrorCode.FORBIDDEN, "当前账号没有管理员权限。");
   }

   static ApiV1Exception storage() {
      return new ApiV1Exception(HttpStatus.SERVICE_UNAVAILABLE, ApiErrorCode.ASSET_STORAGE_ERROR, "导入存储暂不可用，请重试。");
   }
}
