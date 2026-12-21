package ru.clearbarn.logbuilder.template;

import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.servlet.mvc.method.annotation.ResponseEntityExceptionHandler;

@RestControllerAdvice(assignableTypes = TemplateController.class)
class TemplateErrors extends ResponseEntityExceptionHandler {
}
