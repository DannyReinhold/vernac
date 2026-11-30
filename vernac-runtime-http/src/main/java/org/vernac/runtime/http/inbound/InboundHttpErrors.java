// Copyright 2026 Danny Reinhold
// SPDX-License-Identifier: Apache-2.0
package org.vernac.runtime.http.inbound;

import java.util.Objects;
import java.util.function.BiFunction;
import java.util.logging.*;
import org.jspecify.annotations.NullMarked;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.MissingRequestValueException;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.vernac.runtime.*;
import org.vernac.runtime.authorization.AuthorizationException;
import org.vernac.runtime.json.*;
import org.vernac.runtime.ports.*;

/** Safe HTTP defaults, scoped to generated controllers through their generated advice. */
@NullMarked
public final class InboundHttpErrors {
    private InboundHttpErrors() { }
    public record Body(String code, String message) { }
    public record Reply(int status, String code, String message) {
        public Reply {
            if(status<400 || status>599)throw new IllegalArgumentException("Error status must be 4xx or 5xx");
            Objects.requireNonNull(code);Objects.requireNonNull(message);
            if(code.isBlank() || message.isBlank())throw new IllegalArgumentException("Error code and message are required");
        }
    }
    public static final class InvocationFailure extends RuntimeException {
        private final String endpoint;
        private final Exception exception;
        private InvocationFailure(String endpoint, Exception exception) {
            super("Inbound endpoint failed: " + endpoint,exception);this.endpoint=endpoint;this.exception=exception;
        }
        public String endpoint() {return endpoint;}
        public Exception exception() {return exception;}
    }
    public static final class ResponseMappingFailure extends VernacTechnicalException {
        public ResponseMappingFailure(Exception cause) {super("Failed to produce the HTTP response",cause);}
    }
    public static InvocationFailure invocation(String endpoint,Exception error) {
        return error instanceof InvocationFailure existing ? existing : new InvocationFailure(endpoint,error);
    }
    public static InvocationFailure response(String endpoint,Exception error) {
        return new InvocationFailure(endpoint,new ResponseMappingFailure(error));
    }
    /** Unwraps only boundary-owned input wrappers; response failures remain technical. */
    public static Exception policyError(Exception error) {
        var seen = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<Exception,Boolean>());
        while (seen.add(error)) {
            if (error instanceof InvocationFailure f) { error=f.exception(); continue; }
            if (error instanceof MappingContractException && error.getCause() instanceof Exception cause
                    && (cause instanceof MappingContractException || cause instanceof DomainValidationException || cause instanceof DtoContractException)) {
                error=cause; continue;
            }
            break;
        }
        return error;
    }
    public static boolean rejection(Exception error,Enum<?> code) {
        return policyError(error) instanceof PortRejectedException rejected && rejected.code()==code;
    }
    public static boolean errorCode(Exception error, String code) {
        var actual = policyError(error);
        if (actual instanceof NativeValidation.Rejection rejection) return code.equals(rejection.code());
        return actual instanceof IllegalStateException && code.equals(actual.getMessage());
    }

    public static boolean integration(Exception error,String responsibility,IntegrationCategory category) {
        if (!(policyError(error) instanceof PortInvocationException failure) || failure.category()!=category) return false;
        String actual=failure instanceof LocalIntegrationException ? "local" : failure instanceof RemoteIntegrationException ? "remote" : "unknown";
        return actual.equals(responsibility);
    }
    public static boolean matches(Exception error,String selector) {
        error=policyError(error);
        return switch(selector) {
            case "invalidrequest" -> error instanceof HttpMessageNotReadableException || error instanceof MissingRequestValueException
                || error instanceof MethodArgumentTypeMismatchException || error instanceof WireValueException || error instanceof DtoContractException;
            case "invalidcursor" -> error instanceof org.vernac.runtime.pagination.InvalidCursorException;
            case "validation" -> error instanceof DomainValidationException && !(error instanceof org.vernac.runtime.pagination.InvalidCursorException);
            case "notfound" -> error instanceof AggregateNotFoundException;
            case "optimisticconflict" -> optimisticConflict(error);
            case "domainrejection" -> error instanceof VernacDomainException;
            default -> throw new IllegalArgumentException("Unknown inbound error selector");
        };
    }
    private static boolean optimisticConflict(Exception error) {
        return error instanceof OptimisticLockingFailureException
                || error instanceof org.vernac.runtime.StaleAggregateVersionException;
    }

    public static Reply withStatus(Exception error,int status) {
        Reply defaults=defaultReply(error);
        if (authorizationReply(error).isPresent()) return defaults;
        return new Reply(status,defaults.code(),defaults.message());
    }
    /** Only direct or boundary-owned invocation wrappers; never arbitrary cause-chain matching. */
    public static java.util.Optional<Reply> authorizationReply(Exception error) {
        Exception actual = policyError(error);
        if (!(actual instanceof AuthorizationException auth)) return java.util.Optional.empty();
        return java.util.Optional.of(switch (auth.code()) {
            case AUTHENTICATION_REQUIRED -> new Reply(401, auth.code().name(), "Authentication is required.");
            case ACCESS_DENIED -> new Reply(403, auth.code().name(), "You are not allowed to perform this operation.");
            case SCOPE_REQUIRED -> new Reply(403, auth.code().name(), "Select an authorized execution scope.");
            case AUTHORIZATION_CONFIGURATION_ERROR -> new Reply(500, auth.code().name(), "The operation could not be authorized.");
            case AUTHORIZATION_UNAVAILABLE -> new Reply(503, auth.code().name(), "Authorization is temporarily unavailable.");
        });
    }
    public static Reply defaultReply(Exception error) {
        var authorization = authorizationReply(error);
        if (authorization.isPresent()) return authorization.get();
        error=policyError(error);
        if(error instanceof AttachmentUpload.Busy)
            return new Reply(409,"UPLOAD_BUSY","An upload or recovery is in progress. Retry shortly.");
        if(error instanceof MultipartUpload.LimitExceeded)
            return new Reply(413,"UPLOAD_TOO_LARGE","The uploaded file exceeds its size limit.");
        if(error instanceof HttpMessageNotReadableException || error instanceof MissingRequestValueException
                || error instanceof MethodArgumentTypeMismatchException || error instanceof WireValueException || error instanceof DtoContractException)
            return new Reply(400,"INVALID_REQUEST","Check the supplied fields and identifiers.");
        if(error instanceof AggregateNotFoundException)return new Reply(404,"NOT_FOUND","The requested resource was not found.");
        if(optimisticConflict(error))return new Reply(409,"OPTIMISTIC_LOCK_CONFLICT","The resource changed. Reload it before retrying.");
        if(error instanceof org.vernac.runtime.pagination.InvalidCursorException)
            return new Reply(400,"INVALID_CURSOR","Start a new traversal with the same search criteria.");
        if(error instanceof DomainValidationException)return new Reply(422,"DOMAIN_VALIDATION","The supplied values do not meet the domain requirements.");
        if(error instanceof PortRejectedException rejected)return new Reply(422,rejected.code().name(),"The operation was rejected.");
        if(error instanceof VernacDomainException)return new Reply(422,"DOMAIN_REJECTED","The operation was rejected.");
        return new Reply(500,"INTERNAL_ERROR","The operation could not be completed.");
    }
    public static ResponseEntity<Body> respond(Exception error) {return respond(error,InboundHttpErrors::defaults);}
    private static Reply defaults(String endpoint,Exception error) {return defaultReply(error);}
    public static ResponseEntity<Body> respond(Exception error,BiFunction<String,Exception,Reply> handler) {
        var authorization = authorizationReply(error);
        if (authorization.isPresent()) {
            Reply reply = authorization.get();
            if (reply.status() >= 500) Logger.getLogger(InboundHttpErrors.class.getName())
                    .log(Level.SEVERE, "Authorization failure: {0}", reply.code());
            return ResponseEntity.status(reply.status()).body(new Body(reply.code(), reply.message()));
        }
        String endpoint=error instanceof InvocationFailure f?f.endpoint():"request";
        Exception cause=error instanceof InvocationFailure f?f.exception():error;
        Reply reply;
        try {reply=Objects.requireNonNull(handler.apply(endpoint,cause),"Error handler returned null");}
        catch(Exception handlerError) {cause=handlerError;reply=new Reply(500,"INTERNAL_ERROR","The operation could not be completed.");}
        if(reply.status()>=500)Logger.getLogger(InboundHttpErrors.class.getName()).log(Level.SEVERE,"HTTP inbound failure at " + endpoint,cause);
        return ResponseEntity.status(reply.status()).body(new Body(reply.code(),reply.message()));
    }
}
