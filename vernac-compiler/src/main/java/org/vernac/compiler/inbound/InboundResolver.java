// Copyright 2026 Danny Reinhold
// SPDX-License-Identifier: Apache-2.0
package org.vernac.compiler.inbound;

import java.util.*;
import java.util.regex.Pattern;
import com.palantir.javapoet.*;
import org.vernac.compiler.ast.*;
import org.vernac.compiler.analyzer.CompilerDiagnostic;
import org.vernac.compiler.dto.*;
import org.vernac.compiler.mapping.*;
import org.vernac.compiler.pipeline.*;
import org.vernac.compiler.symbols.*;
import org.vernac.language.VernacNames;
import static org.vernac.compiler.mapping.ResolvedMapping.*;

/** Uses the same scalar/VO conversions as outbound ACL and invokes declared usecase inputs. */
public final class InboundResolver {
    private final VernacProject project;
    private final Map<TypeNode,ResolvedType> types;
    private final List<CompilerDiagnostic> errors;
    private final Set<String> routes;
    public InboundResolver(VernacProject project, Map<TypeNode,ResolvedType> types,
            List<CompilerDiagnostic> errors, Set<String> routes) {
        this.project=project; this.types=types; this.errors=errors; this.routes=routes;
    }
    private void validateImplementation(String name, SourceLocation location) {
        if (!org.vernac.compiler.util.JavaImplementations.validName(name))
            error(location, "Invalid Java error implementation class name.");
    }
    private void validateRules(List<InboundHttpAdapterNode.ErrorRule> rules, FileTypeScope scope) {
        Set<String> seen = new HashSet<>();
        for (var rule : rules) {
            if (rule.status() < 400 || rule.status() > 599) error(rule.location(), "Error response status must be 400–599.");
            if (rule.code().map(String::isBlank).orElse(false) || rule.message().map(String::isBlank).orElse(false))
                error(rule.location(), "Public error code and message must not be blank.");
            String key = rule.selector()+":"+rule.responsibility()+":"+rule.category();
            if (rule.selector().equals("errorcode")) {
                if (rule.constant().isBlank()) error(rule.location(), "Inbound error selector code must not be blank.");
                key += ":" + rule.constant();
            }
            if (rule.selector().equals("integration")) {
                try { org.vernac.runtime.ports.IntegrationCategory.valueOf(rule.category()); }
                catch (IllegalArgumentException e) { error(rule.location(), "Unknown integration category: "+rule.category()); }
            }
            if (rule.selector().equals("rejection")) {
                if (rule.rejectionType().isEmpty()) { error(rule.location(), "Rejection requires EnumType.CONSTANT."); continue; }
                var lookup = scope.resolve(rule.rejectionType().get().name(), rule.location()); errors.addAll(lookup.diagnostics());
                if (!(lookup.type().orElse(null) instanceof ResolvedType.Declared d) || d.symbol().kind()!=TypeSymbol.Kind.ENUM) {
                    error(rule.location(), "Rejection code must belong to a declared Vernac enum."); continue;
                }
                types.put(rule.rejectionType().get(), d);
                var symbol = d.symbol();
                boolean exists = project.sources().stream().filter(s -> s.unit().namespace().equals(symbol.identity().namespace()))
                    .flatMap(s -> s.unit().definitions().stream()).filter(n -> n instanceof ValueObjectNode v && v.name().equals(symbol.identity().name()))
                    .map(n -> (ValueObjectNode)n).flatMap(v -> v.enumConstants().stream()).anyMatch(c -> c.name().equals(rule.constant()));
                if (!exists) error(rule.location(), "Unknown rejection constant: "+rule.constant());
                key += ":"+symbol.identity().qualifiedName()+"."+rule.constant();
            }
            if (!seen.add(key)) error(rule.location(), "Duplicate inbound error selector: "+key);
        }
    }
    public ResolvedInbound resolve(InboundHttpAdapterNode adapter, String namespace, FileTypeScope scope) {
        var mvc = new MvcContracts(errors);
        mvc.validate(adapter);
        validateRules(adapter.errorRules(), scope);
        for (var endpoint : adapter.endpoints()) {
            validateRules(endpoint.errorRules(), scope);
            endpoint.errorImplementation().ifPresent(n -> validateImplementation(n, endpoint.location()));
        }
        var schemas = new SchemaContracts().resolve(adapter.name(), adapter.schemas(), errors);
        String dtoPackage = namespace + ".adapter.inbound.http.dto";
        var resolver = new MappingResolver(project,types,errors).context(adapter.name(),namespace,scope,schemas,dtoPackage);
        Map<String,ResolvedInbound.Dependency> dependencies = new LinkedHashMap<>();
        for (var field:adapter.dependencies()) {
            var lookup=scope.resolve(field.type().name(),field.location()); errors.addAll(lookup.diagnostics());
            if (!VernacNames.isIdentifier(field.name()) || field.name().startsWith("__") || field.isMutable()
                    || field.type().isOptional() || !field.type().typeArguments().isEmpty()
                    || !(lookup.type().orElse(null) instanceof ResolvedType.Declared d) || d.symbol().kind()!=TypeSymbol.Kind.USE_CASE) {
                error(field.location(),"Inbound uses requires a non-optional usecase and a valid dependency name."); continue;
            }
            types.put(field.type(),lookup.type().orElseThrow());
            var symbol=((ResolvedType.Declared)lookup.type().orElseThrow()).symbol();
            var usecase=project.sources().stream().filter(s->s.unit().namespace().equals(symbol.identity().namespace()))
                    .flatMap(s->s.unit().definitions().stream()).filter(definition->definition instanceof UseCaseNode u && u.name().equals(symbol.identity().name()))
                    .map(definition->(UseCaseNode)definition).findFirst().orElseThrow();
            if(dependencies.putIfAbsent(field.name(),new ResolvedInbound.Dependency(field,symbol,usecase))!=null)
                error(field.location(),"Duplicate inbound dependency: "+field.name());
            if(!usecase.resultFields().isEmpty()) {
                var fields=new ArrayList<Field>();
                for(var f:usecase.resultFields()) if(types.containsKey(f.type())) {
                    var type=resolver.domain(types.get(f.type()),f.location());
                    if(type!=null)fields.add(new Field(f.name(),type,f.type().isOptional(),false));
                }
                var result=new Type(symbol.identity().qualifiedName()+".Result",
                        ClassName.get(symbol.identity().namespace()+".usecase",usecase.name()).nestedClass("Result"),Kind.RESULT,null,null,null,false);
                resolver.register(result,fields,symbol.identity().qualifiedName()+".Result",field.type().name()+".Result");
            }
        }
        var mappings=resolver.resolve(adapter.name(),adapter.mappings(),namespace,scope,schemas,dtoPackage);
        Map<String,ResolvedMapping> mappingNames=new LinkedHashMap<>(); mappings.forEach(m->mappingNames.put(m.source().name(),m));
        route(adapter.location(),adapter.base(),false);
        adapter.errorImplementation().ifPresent(n -> validateImplementation(n,adapter.location()));
        Set<String> names=new HashSet<>(); var endpoints=new ArrayList<ResolvedInbound.Endpoint>();
        for(var endpoint:adapter.endpoints()) {
            if(!VernacNames.isIdentifier(endpoint.name()) || endpoint.name().startsWith("__")
                    || Set.of("getClass","equals","hashCode","toString","wait","notify","notifyAll","clone","finalize").contains(endpoint.name())
                    || !names.add(endpoint.name())) error(endpoint.location(),"Invalid or duplicate inbound endpoint name: "+endpoint.name());
            route(endpoint.location(),endpoint.route(),true);
            String signature=endpoint.verb()+" "+join(adapter.base(),endpoint.route()).replaceAll("\\{[^}]+}","{}");
            if (routes.contains(signature)) error(endpoint.location(), "Duplicate HTTP route: " + signature);
            else {
                for (String other : routes.stream().sorted().toList()) {
                    String preferred = literalRouteWinner(signature, other);
                    if (preferred != null)
                        errors.add(CompilerDiagnostic.warning(endpoint.location(),
                                "Overlapping HTTP routes " + other + " and " + signature
                                        + ". When both match, the more specific path wins: " + preferred));
                }
                routes.add(signature);
            }
            if(endpoint.status()<200 || endpoint.status()>299)error(endpoint.location(),"Success response status must be 2xx.");
            if(endpoint.status()==204 || endpoint.status()==205) {
                if(endpoint.responseType().isPresent())error(endpoint.location(),"204/205 responses cannot contain a body.");
            }
            Map<String,List<Field>> groups=new LinkedHashMap<>();for(String group:List.of("path","query","header","form"))groups.put(group,new ArrayList<>());
            Set<String> bindings=new HashSet<>();Set<String> pathNames=new HashSet<>();
            var rows = new LinkedHashMap<String, ResolvedInbound.FormRow>();
            for(var b:endpoint.bindings()) {
                if (!adapter.mvc() && (b.kind().equals("form") || b.defaultValue().isPresent() || b.sensitive() || b.blankAbsent() || b.repeated())) {
                    error(b.location(), "Form bindings, defaults and sensitive inputs require inbound mvc.");
                    continue;
                }
                if (b.blankAbsent() && (!Set.of("form", "query").contains(b.kind())
                        || !b.type().isOptional() || b.defaultValue().isPresent()))
                    error(b.location(), "blank absent requires an optional query or form binding without a default.");
                if (b.repeated() && (!Set.of("form", "query").contains(b.kind())
                        || b.type().isOptional() || b.defaultValue().isPresent() || b.blankAbsent()))
                    error(b.location(), "Repeated bindings require a query or form scalar without optionality, default or blank absent.");
                var lookup=BuiltinTypes.find(b.type().name());
                if (b.structured() && (!b.kind().equals("form") || b.sensitive()
                        || !b.externalName().matches("[A-Za-z_][A-Za-z0-9_-]*"))) {
                    error(b.location(), "Structured rows require a non-sensitive form binding with a simple wire name.");
                    continue;
                }
                if(!b.structured() && (lookup.isEmpty() || b.type().name().equals("EventId") || !b.type().typeArguments().isEmpty())) {
                    if (b.kind().equals("form")) {
                        error(b.location(), "Form binding '" + b.name() + "' has unsupported wire type '"
                                + b.type().name() + "'. Use 'form String " + b.name()
                                + "' and convert the submitted value with the value object's factory"
                                + " in an adapter mapping when binding a domain value.");
                    } else {
                        error(b.location(), "HTTP bindings require an approved wire scalar, not a domain type or collection.");
                    }
                    continue;
                }
                if(!VernacNames.isIdentifier(b.name()) || b.name().startsWith("__"))error(b.location(),"Invalid binding name: "+b.name());
                if(b.externalName().isBlank() || b.externalName().codePoints().anyMatch(c->Character.isISOControl(c)))error(b.location(),"Invalid external binding name.");
                if(b.type().isOptional() && (b.kind().equals("path") || lookup.filter(Class::isPrimitive).isPresent()))
                    error(b.location(),"Path values cannot be optional; optional scalar bindings require boxed types.");
                String key=b.kind()+":"+(b.kind().equals("header")?b.externalName().toLowerCase(Locale.ROOT):b.externalName());
                if(!bindings.add(key) || groups.get(b.kind()).stream().anyMatch(f->f.name().equals(b.name())))error(b.location(),"Duplicate HTTP binding: "+b.name());
                if(b.kind().equals("path"))pathNames.add(b.externalName());
                var scalar = new TypeNode(b.type().location(), b.type().name());
                var wire = b.repeated() ? new TypeNode(b.location(), "list", List.of(scalar), false) : scalar;
                var wireType = resolver.resolveType(wire);
                if (wireType == null) continue;
                if (b.structured()) {
                    if (wireType.element() == null || wireType.element().kind() != Kind.DOMAIN
                            || wireType.element().symbol().kind() != org.vernac.compiler.symbols.TypeSymbol.Kind.VALUE_OBJECT) {
                        error(b.location(), "Structured form rows require a value object type.");
                        continue;
                    }
                    var shape = formRow(resolver, wireType.element(), b.location(), new HashSet<>());
                    if (shape == null) continue;
                    rows.put(b.name(), shape);
                }
                groups.get(b.kind()).add(new Field(b.name(), wireType, b.type().isOptional(), false));
            }
            Set<String> placeholders=new HashSet<>();var matcher=Pattern.compile("\\{([^}]+)}").matcher(endpoint.route());while(matcher.find())placeholders.add(matcher.group(1));
            if(!placeholders.equals(pathNames))error(endpoint.location(),"Every path placeholder requires exactly one matching path binding; no unused path bindings.");
            var rootFields=new ArrayList<Field>();
            for(var entry:groups.entrySet()) {
                var container=new Type("request:"+endpoint.name()+":"+entry.getKey(),ClassName.get(Object.class),Kind.RESULT,null,null,null,false);
                resolver.register(container,entry.getValue());rootFields.add(new Field(entry.getKey(),container,false,false));
            }
            if(endpoint.bodyType().isPresent()) {
                if(endpoint.verb().equals("GET"))error(endpoint.location(),"GET endpoints cannot declare a request body.");
                Type body=resolver.resolveType(endpoint.bodyType().get());
                if(body==null || body.kind()!=Kind.DTO)error(endpoint.location(),"Request body requires a non-optional adapter-local schema.");
                else rootFields.add(new Field("body",body,false,false));
            }
            if (endpoint.upload().isPresent()) {
                var upload = new Type("request:" + endpoint.name() + ":upload",
                        ClassName.get(Object.class), Kind.RESULT, null, null, null, false);
                resolver.register(upload, List.of(new Field("version",
                        resolver.resolveType(new TypeNode(endpoint.location(), "UUID")), false, false)));
                rootFields.add(new Field("upload", upload, false, false));
            }
            Type request=new Type("request:"+endpoint.name(),ClassName.get(Object.class),Kind.RESULT,null,null,null,false);resolver.register(request,rootFields);
            if (endpoint.dependency().isEmpty()) {
                var reply = endpoint.view();
                if (!adapter.mvc() || !endpoint.verb().equals("GET")
                        || !endpoint.bindings().isEmpty() || endpoint.bodyType().isPresent() || endpoint.upload().isPresent()
                        || reply.isEmpty() || reply.get().template().isEmpty()
                        || reply.get().modelName().isPresent() || reply.get().absentView().isPresent()
                        || endpoint.absentStatus().isPresent() || endpoint.errorImplementation().isPresent()
                        || !endpoint.errorRules().isEmpty())
                    error(endpoint.location(), "A route without execute must be a plain MVC GET render.");
                continue;
            }
            var dependency=dependencies.get(endpoint.dependency());
            if(dependency==null) {error(endpoint.location(),"Unknown usecase dependency: "+endpoint.dependency());continue;}
            var arguments = arguments(endpoint.location(), endpoint.arguments(), dependency, request, resolver);
            var upload = resolveUpload(adapter, endpoint, dependencies, request, resolver);
            Type result=null;boolean optional=false;
            if(!dependency.usecase().resultFields().isEmpty())result=resolver.resolveType(new TypeNode(endpoint.location(),dependency.symbol().identity().qualifiedName()+".Result"));
            else if(dependency.usecase().resultType().isPresent()) {
                var t=dependency.usecase().resultType().get();optional=t.isOptional();
                if(types.containsKey(t))result=resolver.domain(types.get(t),t.location());
            }
            ResolvedMapping response=null;
            if(endpoint.responseType().isPresent()) {
                Type responseType=resolver.resolveType(endpoint.responseType().get());
                response=mappingNames.get(endpoint.responseMapping().orElse(""));
                if(result==null || responseType==null || responseType.kind()!=Kind.DTO || response==null
                        || response.source().targetType().isOptional()
                        || !response.input().identity().equals(result.identity()) || !response.target().identity().equals(responseType.identity()))
                    error(endpoint.location(),"Response requires a local DTO and a mapping from the exact declared usecase result.");
            } else if(result!=null && !adapter.mvc())error(endpoint.location(),"A value-returning usecase requires an explicit response mapping.");
            if (adapter.mvc()) {
                mvc.result(endpoint, result, optional);
                var content = endpoint.view().flatMap(InboundHttpAdapterNode.View::contentField);
                boolean binary = endpoint.view().map(InboundHttpAdapterNode.View::binary).orElse(false);
                String fieldType = binary ? "java.util.UUID" : "java.lang.String";
                if (content.isPresent() && (result == null || resolver.fields(result).stream().noneMatch(field ->
                        field.name().equals(content.get()) && !field.optional() && field.type().identity().equals(fieldType))))
                    error(endpoint.location(), binary
                            ? "Binary downloads require a non-optional UUID version field on the usecase result."
                            : "Text exports require a non-optional String field on the usecase result.");
                var filename = endpoint.view().flatMap(InboundHttpAdapterNode.View::attachmentName);
                if (binary && filename.isPresent() && (result == null || resolver.fields(result).stream().noneMatch(field ->
                        field.name().equals(filename.get()) && !field.optional()
                                && field.type().identity().equals("java.lang.String"))))
                    error(endpoint.location(), "Binary download filenames require a non-optional String field on the usecase result.");
            }
            if(optional && endpoint.absentStatus().isEmpty() && !adapter.mvc())error(endpoint.location(),"Optional usecase results require on absent respond <status>.");
            if(endpoint.absentStatus().isPresent() && (!optional || !(adapter.mvc() ? Set.of(404,410) : Set.of(204,404,410)).contains(endpoint.absentStatus().get())))
                error(endpoint.location(),adapter.mvc() ? "Absent MVC views require an optional usecase result and status 404 or 410." : "Absent response requires an optional usecase result and status 204, 404 or 410.");
            var redirectInputs = rootFields.stream().filter(field -> !field.name().equals("upload")).toList();
            var redirect = redirect(adapter, endpoint, resolver, redirectInputs, result, scope);
            endpoints.add(new ResolvedInbound.Endpoint(endpoint, dependency, arguments, result, response, redirect, rows, upload));
        }
        if (adapter.mvc()) mvc.reloads(adapter, endpoints);
        for (var rule : adapter.errorRules()) {
            if (rule.view().filter(view -> !view.fields().isEmpty()).isPresent())
                error(rule.location(), "Field feedback requires an endpoint-level MVC redisplay rule.");
        }
        for (var endpoint : adapter.endpoints()) for (var rule : endpoint.errorRules()) {
            var view = rule.view().orElse(null);
            if (view == null || view.fields().isEmpty()) continue;
            if (!adapter.mvc() || view.reload().isEmpty() || rule.status() < 400 || rule.status() >= 500) {
                error(rule.location(), "Field feedback requires a declared form field and an endpoint-level 4xx MVC redisplay rule.");
                continue;
            }
            var seenFields = new HashSet<String>();
            for (String field : view.fields()) {
                if (!seenFields.add(field))
                    error(rule.location(), "Duplicate field feedback target: " + field);
                if (endpoint.bindings().stream().noneMatch(binding -> binding.kind().equals("form")
                        && binding.name().equals(field)))
                    error(rule.location(), "Unknown form field for feedback: " + field);
            }
        }
        if(adapter.endpoints().isEmpty())error(adapter.location(),"An HTTP inbound adapter requires an endpoint.");
        return new ResolvedInbound(schemas,mappings,List.copyOf(dependencies.values()),List.copyOf(endpoints));
    }
    private List<ResolvedInbound.Argument> arguments(SourceLocation location,
            List<MappingAssignmentNode> assignments, ResolvedInbound.Dependency dependency,
            Type request, MappingResolver resolver) {
        Map<String,MappingAssignmentNode> supplied=new LinkedHashMap<>();
        for(var a:assignments)if(supplied.putIfAbsent(a.target(),a)!=null)error(a.location(),"Duplicate usecase argument: "+a.target());
        Set<String> parameters=new HashSet<>();var arguments=new ArrayList<ResolvedInbound.Argument>();
        for(var f:dependency.usecase().parameters()) {
            parameters.add(f.name());var a=supplied.get(f.name());
            if(a==null) {if(!f.type().isOptional())error(location,"Required usecase argument is not mapped: "+f.name());arguments.add(new ResolvedInbound.Argument(f,null,null));continue;}
            var pathParts=new ArrayList<String>();pathParts.add("source");pathParts.addAll(a.path());
            Path path=resolver.path(request,new MappingAssignmentNode(a.location(),a.target(),pathParts,a.mapping()));
            if(path==null)continue;
            if(path.patch()) {error(a.location(),"PATCH instructions require an explicit mapping to an application value.");continue;}
            if(path.optional() && !f.type().isOptional())error(a.location(),"An optional transport value cannot satisfy required usecase argument: "+f.name());
            Type target=types.containsKey(f.type())?resolver.domain(types.get(f.type()),f.location()):null;
            if(target==null) {error(a.location(),"Usecase argument type could not be resolved: "+f.name());continue;}
            Conversion conversion=a.mapping().isPresent()?resolver.named(path.result(),target,a.mapping().get(),a.location()):resolver.automatic(path.result(),target,new HashSet<>());
            if(conversion==null)error(a.location(),"No exact input conversion for "+f.name()+". Specify using <mapping>.");
            else arguments.add(new ResolvedInbound.Argument(f,path,conversion));
        }
        for(var a:supplied.values())if(!parameters.contains(a.target()))error(a.location(),"Unknown usecase argument: "+a.target());
        return arguments;
    }

    private ResolvedInbound.Upload resolveUpload(InboundHttpAdapterNode adapter,
            InboundHttpAdapterNode.Endpoint endpoint, Map<String, ResolvedInbound.Dependency> dependencies,
            Type request, MappingResolver resolver) {
        if (endpoint.upload().isEmpty()) return null;
        var upload = endpoint.upload().orElseThrow();
        var location = endpoint.location();
        if (!adapter.mvc() || !endpoint.verb().equals("POST")
                || !adapter.accessMode().orElse("").equals("authenticated"))
            error(location, "Multipart upload requires an authenticated MVC POST endpoint.");
        if (!upload.part().matches("[A-Za-z_][A-Za-z0-9_-]*")
                || endpoint.bindings().stream().anyMatch(b -> b.kind().equals("form") && b.externalName().equals(upload.part())))
            error(location, "Multipart file requires a distinct simple part name.");
        if (endpoint.arguments().stream().noneMatch(a -> a.path().equals(List.of("upload", "version"))))
            error(location, "Registration must receive the staged upload.version.");
        if (upload.arguments().stream().anyMatch(a -> !a.path().isEmpty() && a.path().getFirst().equals("upload"))) {
            error(location, "Reservation cannot read upload.version before staging.");
            return null;
        }
        var reservation = dependencies.get(upload.dependency());
        if (reservation == null || upload.dependency().equals(endpoint.dependency())) {
            error(location, "Multipart upload requires a separate reservation usecase dependency.");
            return null;
        }
        var usecase = reservation.usecase();
        Type result = null;
        if (!usecase.resultFields().isEmpty()) {
            result = resolver.resolveType(new TypeNode(location, reservation.symbol().identity().qualifiedName() + ".Result"));
        } else if (usecase.resultType().filter(t -> !t.isOptional()).isPresent()) {
            var type = types.get(usecase.resultType().orElseThrow());
            if (type != null) result = resolver.domain(type, location);
        }
        if (result == null || resolver.fields(result).stream().noneMatch(field ->
                field.name().equals(upload.versionField()) && !field.optional() && field.type().identity().equals("java.util.UUID")))
            error(location, "Reservation must return a non-optional UUID version field.");
        return new ResolvedInbound.Upload(reservation, arguments(location, upload.arguments(), reservation, request, resolver));
    }

    private ResolvedInbound.FormRow formRow(MappingResolver resolver, Type type,
                                            SourceLocation location, Set<String> parents) {
        if (type.kind() != Kind.DOMAIN
                || type.symbol().kind() != org.vernac.compiler.symbols.TypeSymbol.Kind.VALUE_OBJECT
                || !parents.add(type.identity())) {
            error(location, "Structured form groups require acyclic value objects with scalar leaves: " + type.identity());
            return null;
        }
        var fields = resolver.fields(type);
        if (fields.isEmpty() || fields.stream().anyMatch(field -> !field.name().matches("[A-Za-z_][A-Za-z0-9_]*"))) {
            error(location, "Structured form groups require named scalar or value-object fields: " + type.identity());
            return null;
        }
        var groups = new LinkedHashMap<String, ResolvedInbound.FormRow>();
        for (var field : fields) {
            if (field.type().kind() == Kind.SCALAR) continue;
            var child = formRow(resolver, field.type(), location, new HashSet<>(parents));
            if (child == null) return null;
            groups.put(field.name(), child);
        }
        return new ResolvedInbound.FormRow(type, fields, groups);
    }

    private ResolvedInbound.Redirect redirect(InboundHttpAdapterNode adapter,
            InboundHttpAdapterNode.Endpoint endpoint, MappingResolver resolver, List<Field> requestFields,
            Type result, FileTypeScope scope) {
        var redirect = endpoint.view().flatMap(InboundHttpAdapterNode.View::redirect).orElse(null);
        if (redirect == null) return null;
        if (redirect.endpoint().isEmpty())
            return new ResolvedInbound.Redirect(redirect.path(), redirect.htmx(), List.of());

        var primary = namedRedirect(adapter, endpoint, resolver, requestFields, result, scope,
                redirect.endpoint().orElseThrow(), redirect.arguments(), redirect.htmx(),
                redirect.choice().isPresent() ? "then branch" : null);
        if (redirect.choice().isEmpty() || primary == null) return primary;
        var choice = redirect.choice().orElseThrow();
        var binding = endpoint.bindings().stream()
                .filter(b -> Set.of("path", "query", "form").contains(b.kind())
                        && (b.kind() + "." + b.name()).equals(choice.binding())
                        && b.type().name().equals("String") && !b.sensitive() && !b.repeated())
                .findFirst().orElse(null);
        if (binding == null) {
            error(endpoint.location(), "A redirect condition requires a declared non-sensitive String path, query or form binding.");
            return null;
        }
        var fallback = namedRedirect(adapter, endpoint, resolver, requestFields, result, scope,
                choice.fallback(), choice.arguments(), redirect.htmx(), "otherwise branch");
        if (fallback == null) return null;
        return new ResolvedInbound.Redirect(primary.path(), primary.htmx(), primary.arguments(),
                new ResolvedInbound.Choice(binding.kind() + "." + binding.externalName(), choice.value(),
                        binding.defaultValue().orElse(null), fallback));
    }

    private ResolvedInbound.Redirect namedRedirect(InboundHttpAdapterNode adapter,
            InboundHttpAdapterNode.Endpoint endpoint, MappingResolver resolver, List<Field> requestFields,
            Type result, FileTypeScope scope, String qualified, List<MappingAssignmentNode> arguments, boolean htmx,
            String branch) {
        int split = qualified.lastIndexOf('.');
        var targetAdapter = split < 0 ? adapter : redirectAdapter(qualified.substring(0, split), endpoint.location(), scope);
        String endpointName = qualified.substring(split + 1);
        var target = targetAdapter == null ? null : targetAdapter.endpoints().stream()
                .filter(candidate -> candidate.name().equals(endpointName) && candidate.verb().equals("GET"))
                .findFirst().orElse(null);
        if (target == null || !targetAdapter.mvc()) {
            error(endpoint.location(), "A named redirect requires a Vernac MVC GET endpoint: " + qualified);
            return null;
        }

        var allowed = target.bindings().stream().filter(binding -> Set.of("path", "query").contains(binding.kind())).toList();
        var root = new Type("redirect:" + endpoint.name(), ClassName.get(Object.class), Kind.RESULT, null, null, null, false);
        var inputs = new ArrayList<>(requestFields.stream().filter(field -> Set.of("path", "query").contains(field.name())).toList());
        if (result != null) inputs.add(new Field("result", result, false, false));
        resolver.register(root, inputs);
        var resolved = new ArrayList<ResolvedInbound.RedirectArgument>();
        var bound = new HashSet<InboundHttpAdapterNode.Binding>();
        for (var argument : arguments) {
            var candidates = allowed.stream().filter(binding -> binding.name().equals(argument.target())
                    || binding.externalName().equals(argument.target())).toList();
            if (candidates.size() != 1 || !bound.add(candidates.getFirst())) {
                error(argument.location(), "Unknown, ambiguous or duplicate redirect parameter: " + argument.target());
                continue;
            }
            var binding = candidates.getFirst();
            if (binding.repeated()) {
                error(argument.location(), "Named redirects require scalar target arguments.");
                continue;
            }
            if (!argument.path().isEmpty()
                    && !Set.of("path", "query", "result").contains(argument.path().getFirst())) {
                String destination = branch == null ? "redirect to " + qualified
                        : branch + " of redirect to " + qualified;
                error(argument.location(), "Invalid source '" + String.join(".", argument.path())
                        + "' for parameter '" + argument.target() + "' in " + destination
                        + ". Allowed sources are path, query and result.");
                continue;
            }
            var parts = new ArrayList<String>();
            parts.add("source");
            parts.addAll(argument.path());
            var source = resolver.path(root, new MappingAssignmentNode(argument.location(),
                    argument.target(), parts, argument.mapping()));
            if (source == null) continue;
            boolean query = binding.kind().equals("query");
            boolean omittable = binding.type().isOptional() || binding.defaultValue().isPresent();
            if (source.patch() || source.optional() && (!query || !omittable)) {
                error(argument.location(), "An optional redirect value needs an optional or defaulted query parameter.");
                continue;
            }
            if (BuiltinTypes.find(binding.type().name()).isEmpty() || !binding.type().typeArguments().isEmpty()) continue;
            var wireType = resolver.resolveType(new TypeNode(binding.type().location(), binding.type().name()));
            if (wireType == null) continue;
            var conversion = argument.mapping().isPresent()
                    ? resolver.named(source.result(), wireType, argument.mapping().orElseThrow(), argument.location())
                    : resolver.automatic(source.result(), wireType, new HashSet<>());
            if (conversion == null) error(argument.location(), "No exact conversion for redirect parameter: " + argument.target());
            else resolved.add(new ResolvedInbound.RedirectArgument(binding.externalName(),
                    query, source, conversion));
        }
        for (var binding : target.bindings()) {
            if (!bound.contains(binding) && !binding.repeated() && !binding.type().isOptional() && binding.defaultValue().isEmpty())
                error(endpoint.location(), "Missing redirect parameter: " + binding.name());
        }
        return new ResolvedInbound.Redirect(join(targetAdapter.base(), target.route()), htmx, resolved);
    }

    private InboundHttpAdapterNode redirectAdapter(String name, SourceLocation at, FileTypeScope scope) {
        var type = scope.resolve(name, at).type().orElse(null);
        if (!(type instanceof ResolvedType.Declared declared)
                || declared.symbol().kind() != TypeSymbol.Kind.INBOUND_HTTP_ADAPTER) return null;
        var symbol = declared.symbol();
        return project.sources().stream().filter(source -> source.path().equals(symbol.sourceFile()))
                .flatMap(source -> source.unit().definitions().stream())
                .filter(definition -> definition.location().equals(symbol.location()))
                .filter(InboundHttpAdapterNode.class::isInstance).map(InboundHttpAdapterNode.class::cast)
                .findFirst().orElse(null);
    }

    public static String join(String base,String route) {
        String result=base.replaceAll("/+$","")+(route.equals("/")?"":route);
        return result.isEmpty()?"/":result;
    }
    private static String literalRouteWinner(String route, String other) {
        String[] segments = route.split("/", -1);
        String[] peer = other.split("/", -1);
        if (segments.length != peer.length) return null;
        int direction = 0;
        for (int i = 0; i < segments.length; i++) {
            if (segments[i].equals(peer[i])) continue;
            if (segments[i].equals("{}") && !peer[i].contains("{}")) {
                if (direction > 0) return null;
                direction = -1;
            } else if (peer[i].equals("{}") && !segments[i].contains("{}")) {
                if (direction < 0) return null;
                direction = 1;
            } else return null;
        }
        return direction > 0 ? route : direction < 0 ? other : null;
    }

    private void route(SourceLocation at,String path,boolean placeholders) {
        if(!path.startsWith("/") || path.contains("//") || path.contains("?") || path.contains("#") || path.contains("*") || path.contains("\\")
                || Arrays.stream(path.split("/")).anyMatch(s->s.equals(".") || s.equals(".."))
                || path.codePoints().anyMatch(c->Character.isISOControl(c) || Character.isWhitespace(c))
                || (!placeholders && (path.contains("{") || path.contains("}"))))error(at,"HTTP paths must be absolute application paths without query, fragment or dot segments.");
        if(placeholders) {
            String stripped=path.replaceAll("\\{[^{}]+}","");
            if(stripped.contains("{") || stripped.contains("}") || Pattern.compile("\\{[^}]*:[^}]*}").matcher(path).find())error(at,"Malformed path placeholder.");
        }
    }
    private void error(SourceLocation at,String message) {errors.add(CompilerDiagnostic.error(at,message));}
}
