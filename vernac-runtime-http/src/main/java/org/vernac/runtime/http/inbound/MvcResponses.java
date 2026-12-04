// Copyright 2026 Danny Reinhold
// SPDX-License-Identifier: Apache-2.0
package org.vernac.runtime.http.inbound;

import jakarta.servlet.http.HttpServletRequest;

import org.jspecify.annotations.*;
import org.springframework.http.*;
import org.springframework.web.servlet.ModelAndView;
import org.springframework.web.servlet.support.RequestContextUtils;
import org.springframework.web.servlet.view.RedirectView;
import org.springframework.web.util.UriComponentsBuilder;
import org.vernac.runtime.tenancy.TenantContext;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;
import java.util.logging.*;

/** Rendering and PRG mechanics; business decisions and transactions remain in usecases. */
@NullMarked
public final class MvcResponses {
    private MvcResponses() {}

    public static String publicMessage(HttpServletRequest request, String key, String fallback) {
        var context = RequestContextUtils.findWebApplicationContext(request);
        if (context == null) return fallback;
        var message = context.getMessage(key, null, fallback, RequestContextUtils.getLocale(request));
        return message == null || message.isBlank() ? fallback : message;
    }

    public static ModelAndView view(
            String template,
            int status,
            @Nullable String modelName,
            @Nullable Object result,
            MvcInputs inputs) {
        var response = new ModelAndView(template);
        response.setStatus(HttpStatusCode.valueOf(status));
        response.addObject("inputs", inputs.publicValues());
        response.addObject("vernacFormSelections", inputs.publicSelections());
        response.addObject("vernacFormFields", inputs.publicFields());
        response.addObject("vernacFormRows", inputs.publicRows());
        response.addObject("vernacFieldErrors", Map.of());
        if (modelName != null) response.addObject(modelName, Objects.requireNonNull(result));
        return response;
    }

    public static ModelAndView attachment(String filename, String text) {
        var disposition = ContentDisposition.attachment().filename(filename).build();
        return new ModelAndView((org.springframework.web.servlet.View) (model, request, response) -> {
            response.setContentType("text/plain;charset=UTF-8");
            response.setHeader(HttpHeaders.CONTENT_DISPOSITION, disposition.toString());
            response.getOutputStream().write(text.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        });
    }

    /** Opens approved storage content for the duration of a binary response. */
    @FunctionalInterface
    public interface DownloadSource {
        InputStream open() throws IOException;
    }

    /**
     * Creates a private attachment response for content already authorized by the caller.
     * The source must reopen the approved version by its storage reference.
     */
    public static ModelAndView binaryAttachment(String filename, DownloadSource source) {
        Objects.requireNonNull(source);
        if (filename.isBlank() || filename.equals(".") || filename.equals("..")
                || filename.indexOf('/') >= 0 || filename.indexOf('\\') >= 0
                || filename.codePoints().anyMatch(Character::isISOControl))
            throw new IllegalArgumentException("Invalid attachment filename.");
        var disposition = ContentDisposition.attachment().filename(filename, StandardCharsets.UTF_8).build();
        return new ModelAndView((org.springframework.web.servlet.View) (model, request, response) -> {
            try (var input = Objects.requireNonNull(source.open())) {
                response.setContentType(MediaType.APPLICATION_OCTET_STREAM_VALUE);
                response.setHeader(HttpHeaders.CONTENT_DISPOSITION, disposition.toString());
                response.setHeader(HttpHeaders.CACHE_CONTROL, "private, no-store");
                response.setHeader("X-Content-Type-Options", "nosniff");
                if (!request.getMethod().equals("HEAD")) input.transferTo(response.getOutputStream());
            }
        });
    }

    /** Exact storage version and display name returned by the application authorization. */
    public record ApprovedVersion(UUID version, String filename) {
        public ApprovedVersion {
            Objects.requireNonNull(version);
            Objects.requireNonNull(filename);
        }
    }

    /**
     * Evaluates the application authorization within the verified tenant scope.
     * An empty result supplies no download. Rendering opens only the authorized
     * approved version under the captured tenant.
     */
    public static Optional<ModelAndView> approvedAttachment(
            AttachmentStorage storage, Supplier<Optional<ApprovedVersion>> authorize) {
        Objects.requireNonNull(storage);
        UUID tenant = TenantContext.requireTenant().value();
        return authorize.get().map(approved -> binaryAttachment(
                approved.filename(), () -> storage.openApproved(tenant, approved.version())));
    }

    public static ModelAndView unsupportedMediaType() {
        return new ModelAndView((org.springframework.web.servlet.View) (model, request, response) ->
                response.sendError(415));
    }

    public static ModelAndView absent(String template, int status, MvcInputs inputs) {
        var response = view(template, status, null, null, inputs);
        response.addObject(
                "error",
                new InboundHttpErrors.Body("NOT_FOUND", "The requested resource was not found."));
        return response;
    }

    public static ModelAndView error(
            String template, InboundHttpErrors.Reply reply, MvcInputs inputs, Exception error) {
        var authorization = InboundHttpErrors.authorizationReply(error);
        if (authorization.isPresent()) return authorizationError(template, authorization.get());
        if (reply.status() >= 500)
            Logger.getLogger(MvcResponses.class.getName())
                    .log(Level.SEVERE, "MVC inbound failure", error);
        var response = view(template, reply.status(), null, null, inputs);
        response.addObject("error", new InboundHttpErrors.Body(reply.code(), reply.message()));
        return response;
    }

    public static ModelAndView redisplay(
            Supplier<ModelAndView> loader,
            InboundHttpErrors.Reply reply,
            MvcInputs inputs,
            String fallback,
            Exception original) {
        return redisplayFields(loader, reply, inputs, fallback, original, List.of());
    }

    public static ModelAndView redisplay(
            Supplier<ModelAndView> loader, InboundHttpErrors.Reply reply, MvcInputs inputs,
            String fallback, Exception original, @Nullable String field) {
        return redisplayFields(loader, reply, inputs, fallback, original,
                field == null ? List.of() : List.of(field));
    }

    public static ModelAndView redisplayFields(
            Supplier<ModelAndView> loader, InboundHttpErrors.Reply reply, MvcInputs inputs,
            String fallback, Exception original, List<String> fields) {
        var authorization = InboundHttpErrors.authorizationReply(original);
        if (authorization.isPresent()) return authorizationError(fallback, authorization.get());
        try {
            var response = Objects.requireNonNull(loader.get());
            response.setStatus(HttpStatusCode.valueOf(reply.status()));
            response.addObject("inputs", inputs.publicValues());
            response.addObject("vernacFormSelections", inputs.publicSelections());
            response.addObject("vernacFormFields", inputs.publicFields());
            response.addObject("vernacFormRows", inputs.publicRows());
            response.addObject("error", new InboundHttpErrors.Body(reply.code(), reply.message()));
            var fieldErrors = new LinkedHashMap<String, String>();
            if (original instanceof WireValueException wire) fieldErrors.putAll(wire.fieldErrors());
            if (original instanceof MvcInputs.RejectedFormValues values) fieldErrors.putAll(values.fieldErrors());
            if (original instanceof MvcInputs.RejectedRows rows)
                rows.keys().forEach(key -> fieldErrors.put(key, reply.message()));
            boolean bindingFailure = original instanceof MvcInputs.RejectedFormValues;
            for (String field : fields) {
                if (!bindingFailure || fieldErrors.containsKey(field)) {
                    fieldErrors.put(field, reply.message());
                    if (fields.size() == 1) response.addObject("vernacInvalidField", field);
                }
            }
            response.addObject("vernacFieldErrors", Map.copyOf(fieldErrors));
            if (reply.status() >= 500)
                Logger.getLogger(MvcResponses.class.getName())
                        .log(Level.SEVERE, "MVC inbound failure", original);
            return response;
        } catch (Exception reload) {
            return failure(fallback, inputs, reload);
        }
    }

    public static ModelAndView failure(String fallback, MvcInputs inputs, Exception error) {
        return error(
                fallback,
                new InboundHttpErrors.Reply(
                        500, "INTERNAL_ERROR", "The operation could not be completed."),
                inputs,
                error);
    }

    private static ModelAndView authorizationError(String template, InboundHttpErrors.Reply reply) {
        if (reply.status() >= 500) Logger.getLogger(MvcResponses.class.getName())
                .log(Level.SEVERE, "Authorization failure: {0}", reply.code());
        var response = new ModelAndView(template);
        response.setStatus(HttpStatusCode.valueOf(reply.status()));
        response.addObject("error", new InboundHttpErrors.Body(reply.code(), reply.message()));
        return response; // No loader, echoed inputs or previously supplied model data.
    }

    /** Expands a compiler-verified local route using URI-encoded path values. */
    public static String redirectPath(String template, Map<String, ?> variables) {
        return redirectPath(template, variables, List.of());
    }

    public static String redirectPath(String template, Map<String, ?> variables, List<Map.Entry<String, ?>> query) {
        for (var value : variables.values()) {
            String segment = value.toString();
            if (segment.isEmpty() || segment.equals(".") || segment.equals(".."))
                throw new IllegalArgumentException("Redirect path segments must be nonempty and cannot be dot segments");
        }
        var uri = UriComponentsBuilder.fromPath(template);
        var arguments = new LinkedHashMap<String, Object>(variables);
        int index = 0;
        for (var entry : query) {
            Object queryValue = entry.getValue();
            if (queryValue instanceof Optional<?> optional) {
                if (optional.isEmpty()) continue;
                queryValue = optional.orElseThrow();
            }
            String name;
            do { name = "vernacQuery" + index++; } while (arguments.containsKey(name));
            String value;
            do { value = "vernacQuery" + index++; } while (arguments.containsKey(value));
            arguments.put(name, entry.getKey());
            arguments.put(value, queryValue);
            uri.queryParam("{" + name + "}", "{" + value + "}");
        }
        return uri.encode().buildAndExpand(arguments).toUriString();
    }

    public static ModelAndView htmxRedirect(
            String target, boolean post, @Nullable String notice, HttpServletRequest request) {
        if (!"true".equalsIgnoreCase(request.getHeader("HX-Request"))) {
            var standard = Objects.requireNonNull(redirect(target, post, notice, request).getView());
            return new ModelAndView((org.springframework.web.servlet.View) (model, req, response) -> {
                response.addHeader("Vary", "HX-Request");
                standard.render(model, req, response);
            });
        }

        putNotice(notice, request);
        var view = (org.springframework.web.servlet.View) (model, req, response) -> {
            String location = req.getContextPath() + target;
            RequestContextUtils.saveOutputFlashMap(location, req, response);
            response.addHeader("Vary", "HX-Request");
            response.setStatus(HttpStatus.OK.value());
            response.setHeader("HX-Redirect", location);
        };
        return new ModelAndView(view);
    }

    public static ModelAndView redirect(
            String target, boolean post, @Nullable String notice, HttpServletRequest request) {
        var redirect = new RedirectView(target, true);
        redirect.setExposeModelAttributes(false);
        redirect.setStatusCode(post ? HttpStatus.SEE_OTHER : HttpStatus.FOUND);
        putNotice(notice, request);
        return new ModelAndView(redirect);
    }

    private static void putNotice(@Nullable String notice, HttpServletRequest request) {
        if (notice != null) {
            var flash =
                    Objects.requireNonNull(
                            RequestContextUtils.getOutputFlashMap(request), "No MVC flash context");
            flash.put("notice", notice);
        }
    }
}
