package ru.clearbarn.logbuilder.access;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

@RestControllerAdvice
class SignInErrors {
    @ExceptionHandler(SignInFailure.class)
    ResponseEntity<?> handle(SignInFailure failure, HttpServletRequest request, HttpServletResponse response) {
        SessionAccess.noStore(response);
        String message = switch (failure.status) {
            case UNAUTHORIZED -> "Требуется повторный вход.";
            case FORBIDDEN -> "Доступ запрещён.";
            default -> "Сервис входа временно недоступен.";
        };
        if (request.getRequestURI().startsWith("/auth/clearbarn/")) {
            return ResponseEntity.status(failure.status).contentType(MediaType.valueOf("text/html;charset=UTF-8"))
                .body("<!doctype html><html lang=\"ru\"><meta charset=\"utf-8\"><title>ClearBarn</title><p>"
                    + message + "</p><a href=\"/auth/clearbarn/login\">Войти заново</a></html>");
        }
        return ResponseEntity.status(failure.status).contentType(MediaType.APPLICATION_PROBLEM_JSON)
            .body(ProblemDetail.forStatusAndDetail(failure.status, message));
    }
}
