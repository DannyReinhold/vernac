// Copyright 2026 Danny Reinhold
// SPDX-License-Identifier: Apache-2.0
package org.vernac.runtime.http.inbound;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.mvc.method.RequestMappingInfo;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;
import org.springframework.web.util.ServletRequestPathUtils;
import org.springframework.web.util.UrlPathHelper;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/** Inspects the effective Spring registrations for a representative application request. */
public final class MvcRouteAudit {
    private MvcRouteAudit() {}

    public record Overlap(List<HandlerMethod> candidates, Optional<HandlerMethod> winner) {
        public Overlap {
            candidates = List.copyOf(candidates);
        }
    }

    /** Empty when fewer than two distinct handlers match. A missing winner means Spring's best matches tie. */
    public static Optional<Overlap> inspect(RequestMappingHandlerMapping mapping, HttpServletRequest request) {
        String pathAttribute = mapping.usesPathPatterns()
                ? ServletRequestPathUtils.PATH_ATTRIBUTE : UrlPathHelper.PATH_ATTRIBUTE;
        Object previous = request.getAttribute(pathAttribute);
        try {
            if (mapping.usesPathPatterns()) ServletRequestPathUtils.parseAndCache(request);
            else mapping.getUrlPathHelper().resolveAndCacheLookupPath(request);

            var candidates = new ArrayList<Match>();
            mapping.getHandlerMethods().forEach((registration, handler) -> {
                var match = registration.getMatchingCondition(request);
                if (match != null) candidates.add(new Match(match, handler));
            });
            candidates.sort((left, right) -> left.mapping().compareTo(right.mapping(), request));
            var handlers = candidates.stream().map(Match::handler).distinct().toList();
            if (handlers.size() < 2) return Optional.empty();
            var first = candidates.getFirst();
            boolean tie = candidates.stream().anyMatch(candidate -> !first.handler().equals(candidate.handler())
                    && first.mapping().compareTo(candidate.mapping(), request) == 0);
            return Optional.of(new Overlap(handlers, tie ? Optional.empty() : Optional.of(first.handler())));
        } finally {
            if (previous == null) request.removeAttribute(pathAttribute);
            else request.setAttribute(pathAttribute, previous);
        }
    }

    private record Match(RequestMappingInfo mapping, HandlerMethod handler) {}
}
