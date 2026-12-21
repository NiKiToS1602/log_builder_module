package ru.clearbarn.logbuilder.access;

import org.springframework.http.HttpStatus;

final class SignInFailure extends RuntimeException {
    final HttpStatus status;

    SignInFailure(HttpStatus status) {
        super(status.getReasonPhrase());
        this.status = status;
    }

    static SignInFailure unauthorized() { return new SignInFailure(HttpStatus.UNAUTHORIZED); }
    static SignInFailure unavailable() { return new SignInFailure(HttpStatus.SERVICE_UNAVAILABLE); }
    static SignInFailure forbidden() { return new SignInFailure(HttpStatus.FORBIDDEN); }
}
