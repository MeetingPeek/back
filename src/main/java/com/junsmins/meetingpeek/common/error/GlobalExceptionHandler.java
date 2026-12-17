package com.junsmins.meetingpeek.common.error;

import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.context.request.WebRequest;
import org.springframework.web.servlet.mvc.method.annotation.ResponseEntityExceptionHandler;

@RestControllerAdvice
public class GlobalExceptionHandler extends ResponseEntityExceptionHandler {

	@ExceptionHandler(ApiException.class)
	public ResponseEntity<Object> handleApiException(ApiException exception, WebRequest request) {
		HttpStatus status = exception.getStatus();
		if (status.is5xxServerError()) {
			return handleExceptionInternal(exception, null, HttpHeaders.EMPTY, status, request);
		}
		return super.handleExceptionInternal(exception,
				new ApiErrorResponse(exception.getCode(), exception.getMessage()), HttpHeaders.EMPTY, status, request);
	}

	@ExceptionHandler(Exception.class)
	public ResponseEntity<Object> handleUnexpectedException(Exception exception, WebRequest request) {
		return handleExceptionInternal(exception, null, HttpHeaders.EMPTY, HttpStatus.INTERNAL_SERVER_ERROR, request);
	}

	@Override
	protected ResponseEntity<Object> handleExceptionInternal(Exception exception, Object body,
			HttpHeaders headers, HttpStatusCode status, WebRequest request) {
		if (status.is5xxServerError()) {
			logger.error("API request failed", exception);
		}

		HttpStatus standardStatus = HttpStatus.resolve(status.value());
		String code = standardStatus == null ? "HTTP_" + status.value() : standardStatus.name();
		String message = switch (status.value()) {
			case 400 -> "요청 형식이나 입력값을 확인해 주세요.";
			case 404 -> "요청한 경로 또는 리소스를 찾을 수 없습니다.";
			case 405 -> "지원하지 않는 HTTP 메서드입니다.";
			case 415 -> "지원하지 않는 요청 본문 형식입니다.";
			default -> status.is5xxServerError() ? "서버에서 요청을 처리하는 중 오류가 발생했습니다." : "요청을 처리할 수 없습니다.";
		};

		return super.handleExceptionInternal(exception, new ApiErrorResponse(code, message), headers, status, request);
	}

	@Override
	protected ResponseEntity<Object> createResponseEntity(Object body, HttpHeaders headers,
			HttpStatusCode status, WebRequest request) {
		HttpHeaders responseHeaders = new HttpHeaders();
		responseHeaders.putAll(headers);
		responseHeaders.setContentType(MediaType.APPLICATION_JSON);
		return super.createResponseEntity(body, responseHeaders, status, request);
	}
}
