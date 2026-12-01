package com.jipi.ticket_ledger.global.exception;

import com.jipi.ticket_ledger.global.log.LogEvents;
import com.jipi.ticket_ledger.payment.application.port.out.PaymentGatewayTemporarilyUnavailableException;
import com.jipi.ticket_ledger.queue.application.QueueAdmissionRequiredException;
import com.jipi.ticket_ledger.queue.application.QueueTemporarilyUnavailableException;
import com.jipi.ticket_ledger.reservation.application.lock.SeatLockInfrastructureException;
import com.jipi.ticket_ledger.reservation.application.lock.SeatLockTemporarilyUnavailableException;
import jakarta.persistence.EntityNotFoundException;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.support.DefaultMessageSourceResolvable;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

@Slf4j
@RestControllerAdvice
public class GlobalExceptionHandler {

    // 예외를 한 곳에서 로깅한다. traceId/userId 는 MDC 로 모든 로그 줄에 자동 부착된다.
    // 클라이언트 책임(4xx)은 warn(스택 생략), 서버 책임(5xx)은 error(스택 포함)로 구분한다.

    @ExceptionHandler(EntityNotFoundException.class)
    public ResponseEntity<ErrorResponse> handleNotFound(EntityNotFoundException e) {
        log.warn("event={} code=NOT_FOUND status=404 message={}", LogEvents.API_ERROR, e.getMessage());
        return ResponseEntity.status(HttpStatus.NOT_FOUND)
                .body(new ErrorResponse("NOT_FOUND", e.getMessage()));
    }

    @ExceptionHandler(IllegalStateException.class)
    public ResponseEntity<ErrorResponse> handleIllegalState(IllegalStateException e) {
        log.warn("event={} code=ILLEGAL_STATE status=409 message={}", LogEvents.API_ERROR, e.getMessage());
        return ResponseEntity.status(HttpStatus.CONFLICT)
                .body(new ErrorResponse("ILLEGAL_STATE", e.getMessage()));
    }

    // 로그인 인증 실패는 401 + 제네릭 메시지로만 응답한다(계정 존재 여부 비노출).
    // 거부 사유는 AuthService 가 AUTH_LOGIN_REJECT reason=... 로 이미 남기므로 여기서 중복 로깅하지 않는다.
    @ExceptionHandler(InvalidCredentialsException.class)
    public ResponseEntity<ErrorResponse> handleInvalidCredentials(InvalidCredentialsException e) {
        return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                .body(new ErrorResponse("INVALID_CREDENTIALS", e.getMessage()));
    }

    @ExceptionHandler(IllegalArgumentException.class)
    public ResponseEntity<ErrorResponse> handleIllegalArgument(IllegalArgumentException e) {
        log.warn("event={} code=BAD_REQUEST status=400 message={}", LogEvents.API_ERROR, e.getMessage());
        return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                .body(new ErrorResponse("BAD_REQUEST", e.getMessage()));
    }

    @ExceptionHandler(MethodArgumentNotValidException.class)
    public ResponseEntity<ErrorResponse> handleValidation(MethodArgumentNotValidException e) {
        String message = e.getBindingResult().getFieldErrors().stream()
                .findFirst()
                .map(DefaultMessageSourceResolvable::getDefaultMessage)
                .orElse("잘못된 요청입니다.");

        log.warn("event={} code=BAD_REQUEST status=400 message={}", LogEvents.API_ERROR, message);
        return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                .body(new ErrorResponse("BAD_REQUEST", message));
    }

    // 바디가 JSON 이 아니거나 요청 DTO 모양과 맞지 않으면(예: 객체 자리에 문자열) 클라이언트 잘못이므로 400.
    // 파서 메시지에는 내부 타입명이 섞이므로 클라이언트에는 고정 문구만 준다.
    @ExceptionHandler(HttpMessageNotReadableException.class)
    public ResponseEntity<ErrorResponse> handleNotReadable(HttpMessageNotReadableException e) {
        log.warn("event={} code=BAD_REQUEST status=400 message={}", LogEvents.API_ERROR, "UNREADABLE_REQUEST_BODY");
        return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                .body(new ErrorResponse("BAD_REQUEST", "요청 본문 형식이 올바르지 않습니다."));
    }

    @ExceptionHandler(DataAccessException.class)
    public ResponseEntity<ErrorResponse> handleDataAccess(DataAccessException e) {
        // DB 예외 메시지에는 SQL/스키마 등 내부 정보가 섞일 수 있어 클라이언트에는 절대 노출하지 않는다.
        // 상세(메시지·스택)는 서버 로그에만 남기고, traceId/userId 는 MDC 로 자동 부착돼 추적 가능하다.
        log.error("event={} code=DB_ERROR status=500 message={}", LogEvents.API_ERROR, e.getMessage(), e);
        return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                .body(new ErrorResponse("INTERNAL_SERVER_ERROR", "서버 내부 오류가 발생했습니다."));
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<ErrorResponse> handleException(Exception e) {
        log.error("event={} code=INTERNAL_SERVER_ERROR status=500", LogEvents.API_ERROR, e);
        return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                .body(new ErrorResponse("INTERNAL_SERVER_ERROR", "서버 내부 오류가 발생했습니다."));
    }

    @ExceptionHandler(AuthUnauthorizedException.class)
    public ResponseEntity<ErrorResponse> handleAuthUnauthorized(AuthUnauthorizedException e) {
        log.warn("event={} code=AUTH_REQUIRED status=401 message={}", LogEvents.API_ERROR, e.getMessage());
        return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                .body(new ErrorResponse("AUTH_REQUIRED", "인증이 필요합니다."));
    }

    // 인가(BOLA) 실패: 인증은 됐으나 본인 소유가 아닌 리소스 접근. 거부 사유는 호출부가 이미 warn 로그로 남긴다.
    @ExceptionHandler(ForbiddenAccessException.class)
    public ResponseEntity<ErrorResponse> handleForbiddenAccess(ForbiddenAccessException e) {
        log.warn("event={} code=FORBIDDEN status=403 message={}", LogEvents.API_ERROR, e.getMessage());
        return ResponseEntity.status(HttpStatus.FORBIDDEN)
                .body(new ErrorResponse("FORBIDDEN", e.getMessage()));
    }

    @ExceptionHandler(CacheTemporarilyUnavailableException.class)
    public ResponseEntity<ErrorResponse> handleCacheTemporarilyUnavailable(CacheTemporarilyUnavailableException e) {
        log.warn("event={} code=CACHE_TEMPORARILY_UNAVAILABLE status=503 retryAfter={}",
                LogEvents.API_ERROR, e.getRetryAfterSeconds());
        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                .header(HttpHeaders.RETRY_AFTER, Long.toString(e.getRetryAfterSeconds()))
                .body(new ErrorResponse("CACHE_TEMPORARILY_UNAVAILABLE", e.getMessage()));
    }

    @ExceptionHandler(PaymentGatewayTemporarilyUnavailableException.class)
    public ResponseEntity<ErrorResponse> handlePaymentGatewayTemporarilyUnavailable(
            PaymentGatewayTemporarilyUnavailableException e
    ) {
        log.warn("event={} code=PAYMENT_GATEWAY_TEMPORARILY_UNAVAILABLE status=503 retryAfter={}",
                LogEvents.API_ERROR, e.getRetryAfterSeconds());
        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                .header(HttpHeaders.RETRY_AFTER, Long.toString(e.getRetryAfterSeconds()))
                .body(new ErrorResponse("PAYMENT_GATEWAY_TEMPORARILY_UNAVAILABLE", e.getMessage()));
    }

    @ExceptionHandler(RedisConnectionFailureException.class)
    public ResponseEntity<ErrorResponse> handleRedisConnectionFailure(RedisConnectionFailureException e) {
        log.error("event={} code=REDIS_TEMPORARILY_UNAVAILABLE status=503", LogEvents.API_ERROR, e);
        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                .header(HttpHeaders.RETRY_AFTER, "1")
                .body(new ErrorResponse("REDIS_TEMPORARILY_UNAVAILABLE", "잠시 후 다시 시도해 주세요."));
    }

    @ExceptionHandler(QueueAdmissionRequiredException.class)
    public ResponseEntity<ErrorResponse> handleQueueAdmissionRequired(QueueAdmissionRequiredException e) {
        log.warn("event={} code=QUEUE_ADMISSION_REQUIRED status=428", LogEvents.API_ERROR);
        return ResponseEntity.status(HttpStatus.PRECONDITION_REQUIRED)
                .body(new ErrorResponse("QUEUE_ADMISSION_REQUIRED", e.getMessage()));
    }

    @ExceptionHandler(QueueTemporarilyUnavailableException.class)
    public ResponseEntity<ErrorResponse> handleQueueTemporarilyUnavailable(QueueTemporarilyUnavailableException e) {
        log.warn("event={} code=QUEUE_TEMPORARILY_UNAVAILABLE status=503 retryAfter={}",
                LogEvents.API_ERROR, e.getRetryAfterSeconds());
        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                .header(HttpHeaders.RETRY_AFTER, Long.toString(e.getRetryAfterSeconds()))
                .body(new ErrorResponse("QUEUE_TEMPORARILY_UNAVAILABLE", e.getMessage()));
    }

    @ExceptionHandler(SeatLockTemporarilyUnavailableException.class)
    public ResponseEntity<ErrorResponse> handleSeatLockTemporarilyUnavailable(
            SeatLockTemporarilyUnavailableException e
    ) {
        log.warn("event={} code=SEAT_LOCK_TEMPORARILY_UNAVAILABLE status=503 retryAfter={}",
                LogEvents.API_ERROR, e.getRetryAfterSeconds());
        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                .header(HttpHeaders.RETRY_AFTER, Long.toString(e.getRetryAfterSeconds()))
                .body(new ErrorResponse("SEAT_LOCK_TEMPORARILY_UNAVAILABLE", e.getMessage()));
    }

    @ExceptionHandler(SeatLockInfrastructureException.class)
    public ResponseEntity<ErrorResponse> handleSeatLockInfrastructure(SeatLockInfrastructureException e) {
        log.error("event={} code=SEAT_LOCK_INFRASTRUCTURE_ERROR status=503", LogEvents.API_ERROR, e);
        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                .header(HttpHeaders.RETRY_AFTER, "1")
                .body(new ErrorResponse("SEAT_LOCK_TEMPORARILY_UNAVAILABLE", "잠시 후 다시 시도해 주세요."));
    }
}
