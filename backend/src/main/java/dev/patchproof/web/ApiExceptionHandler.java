package dev.patchproof.web;

import dev.patchproof.inventory.InvalidInventoryException;
import dev.patchproof.scm.NoRepositoryAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.server.ResponseStatusException;

@RestControllerAdvice
public class ApiExceptionHandler {

    @ExceptionHandler({IllegalArgumentException.class, InvalidInventoryException.class})
    ProblemDetail badRequest(RuntimeException e) {
        return ProblemDetail.forStatusAndDetail(HttpStatus.BAD_REQUEST, e.getMessage());
    }

    @ExceptionHandler(NoRepositoryAccessException.class)
    ProblemDetail noAccess(NoRepositoryAccessException e) {
        return ProblemDetail.forStatusAndDetail(HttpStatus.CONFLICT, e.getMessage());
    }

    /** Keeps the reason (e.g. which setting is invalid) so the dashboard can show it next to the form. */
    @ExceptionHandler(ResponseStatusException.class)
    ProblemDetail status(ResponseStatusException e) {
        ProblemDetail problem = ProblemDetail.forStatus(e.getStatusCode());
        if (e.getReason() != null) problem.setDetail(e.getReason());
        return problem;
    }
}
