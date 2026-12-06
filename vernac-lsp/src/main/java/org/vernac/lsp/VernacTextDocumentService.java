// Copyright 2026 Danny Reinhold
// SPDX-License-Identifier: Apache-2.0

package org.vernac.lsp;

import org.antlr.v4.runtime.CharStream;
import org.antlr.v4.runtime.CharStreams;
import org.antlr.v4.runtime.CommonTokenStream;
import org.antlr.v4.runtime.Token;
import org.antlr.v4.runtime.tree.ParseTree;
import org.eclipse.lsp4j.*;
import org.eclipse.lsp4j.jsonrpc.messages.Either;
import org.eclipse.lsp4j.services.LanguageClient;
import org.eclipse.lsp4j.services.TextDocumentService;
import org.vernac.compiler.parser.VernacLexer;
import org.vernac.compiler.parser.VernacParser;
import org.vernac.language.VernacNames;

import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.regex.Matcher;
import java.util.StringJoiner;
import java.util.regex.Pattern;

public class VernacTextDocumentService implements TextDocumentService {

    private static final Set<String> DSL_KEYWORDS = Set.of(
            "role", "permission", "requires", "authenticated", "all", "any",
            "term", "description", "example", "note", "GET", "POST", "PUT", "PATCH", "DELETE",
            "application", "activate", "bind", "to", "module", "export", "binary", "upload", "maxBytes", "reserve", "version", "fileField", "rejection", "integration", "invalid", "request", "validation", "found", "optimistic", "conflict", "domain", "when", "then", "otherwise", "default", "reject", "fail", "local", "remote", "unknown", "status",
            "client", "base", "body", "response", "errors", "path", "query", "header",
            "counted", "cursor", "offset", "counting", "where", "and", "or", "not", "order", "asc", "desc", "is", "absent", "present", "like", "contains", "starts", "ends", "with",
            "namespace", "package", "import", "as", "id",
            "tenant", "global", "tenancy", "authorization", "explicit", "aggregate", "value", "entity", "event", "recorded", "synchronous", "deferred", "service", "external", "schema",
            "inbound", "http", "mvc", "access", "public", "render", "model", "redirect", "redisplay", "form", "sensitive", "error", "view", "message", "respond", "configuration", "from", "using", "naming", "named", "patch", "repository", "for", "table", "find", "custom", "validates", "require",
            "read", "modify", "behavior", "java", "imports", "implemented", "by", "mut", "unique", "invariant", "mapping", "list", "set",
            "port", "adapter", "rest", "on", "throw", "throws",
            "component", "include", "page", "heading", "text", "layout", "theme",
            "empty", "submit", "textField", "label", "button", "variant", "pagination", "link", "at",
            "group", "style", "copy", "placeholder", "maxLength", "textarea", "inputField", "rows", "initial",
            "checkbox", "hiddenField", "selectField", "radioGroup", "option", "options", "blank", "many",
            "multiSelect", "checkboxGroup", "slot", "fill", "send", "field",
            "usecase", "use", "uses", "returns", "execute", "listener",
            "vernac", "let", "match", "suite", "scenario", "profile", "given", "expect", "rejects"
    );

    private static final Set<String> JAVA_KEYWORDS = Set.of(
            "abstract", "assert", "boolean", "break", "byte", "case", "catch", "char",
            "class", "const", "continue", "default", "do", "double", "else", "enum",
            "extends", "final", "finally", "float", "for", "goto", "if", "implements",
            "instanceof", "int", "interface", "long", "native", "new", "null",
            "public", "private", "protected", "record",
            "return", "short", "static", "strictfp", "super", "switch", "synchronized",
            "this", "throw", "throws", "transient", "try", "var", "void", "volatile", "while",
            "true", "false"
    );

    private static final Pattern INBOUND_ACCESS_POSITION = Pattern.compile(
            "(?:^|[;}] )adapter [^ ]+ inbound (?:http|mvc) (?:uses [^{};]+)?"
                    + "\\{(?: base <string> ;)?(?: (access)(?: ([a-z]+))?| ([a-z]+))?$");

    private final VernacProjectDiagnostics projects;

    public VernacTextDocumentService() {
        this(new VernacProjectDiagnostics());
    }

    VernacTextDocumentService(VernacProjectDiagnostics projects) {
        this.projects = projects;
    }

    private static void collectSemanticOffsets(ParseTree tree, Set<Integer> offsets, Set<Integer> enumOffsets,
                                               Set<Integer> selectors) {
        if (tree instanceof VernacParser.EnumConstantContext constant && constant.name != null)
            enumOffsets.add(constant.name.getStart().getStartIndex());
        if (tree instanceof VernacParser.ConfigurationEntryContext entry && entry.configType != null)
            offsets.add(entry.configType.getStart().getStartIndex());
        if (tree instanceof VernacParser.TypeNameContext name) offsets.add(name.getStart().getStartIndex());
        if (tree instanceof VernacParser.TypeContext type && type.rawType != null)
            offsets.add(type.rawType.getStop().getStartIndex());
        if (tree instanceof VernacParser.NativeBehaviorStatementContext statement) {
            if (statement.loopSelector != null) selectors.add(statement.loopSelector.getStartIndex());
            if (statement.iterationSelector != null) selectors.add(statement.iterationSelector.getStartIndex());
        }
        if (tree instanceof VernacParser.KeywordSelectorPartContext selector) {
            int offset = selector.getStart().getStartIndex();
            if (selector.getParent() instanceof VernacParser.UnaryMessageContext unary
                    && unary.keywordPrimary().getText().equals("RoundingMode")) {
                enumOffsets.add(offset);
            } else {
                selectors.add(offset);
            }
        }
        for (int i = 0; i < tree.getChildCount(); i++) {
            collectSemanticOffsets(tree.getChild(i), offsets, enumOffsets, selectors);
        }
    }

    public void setClient(LanguageClient client) {
        projects.connect(client);
    }

    @Override
    public void didOpen(DidOpenTextDocumentParams params) {
        var document = params.getTextDocument();
        projects.open(document.getUri(), document.getText(), document.getVersion());
    }

    @Override
    public void didChange(DidChangeTextDocumentParams params) {
        if (!params.getContentChanges().isEmpty()) {
            var document = params.getTextDocument();
            projects.change(document.getUri(), params.getContentChanges().getLast().getText(), document.getVersion());
        }
    }

    @Override
    public void didClose(DidCloseTextDocumentParams params) {
        projects.close(params.getTextDocument().getUri());
    }

    // ==========================================
    // 2. Semantic Highlighting Tokens
    // ==========================================

    @Override
    public void didSave(DidSaveTextDocumentParams params) {
        projects.refresh();
    }

    @Override
    public CompletableFuture<SemanticTokens> semanticTokensFull(SemanticTokensParams params) {
        String uri = params.getTextDocument().getUri();
        String content = projects.text(uri);
        if (content == null || content.isEmpty()) {
            return CompletableFuture.completedFuture(new SemanticTokens(List.of()));
        }

        CharStream stream = CharStreams.fromString(content);
        VernacLexer lexer = new VernacLexer(stream);
        lexer.removeErrorListeners();

        List<RawToken> collected = new ArrayList<>();

        String[] sourceLines = content.split("\n", -1);
        Set<Integer> typeOffsets = new HashSet<>();
        Set<Integer> enumOffsets = new HashSet<>();
        var parser = new VernacParser(new CommonTokenStream(new VernacLexer(CharStreams.fromString(content))));
        parser.removeErrorListeners();
        Set<Integer> selectors = new HashSet<>();
        var tree = uri.contains("/src/test/vernac/") ? parser.testCompilationUnit() : parser.compilationUnit();
        collectSemanticOffsets(tree, typeOffsets, enumOffsets, selectors);
        for (Token token = lexer.nextToken(); token.getType() != Token.EOF; token = lexer.nextToken()) {
            String text = token.getText();
            int line = token.getLine() - 1;
            int startChar = sourceLines[line].offsetByCodePoints(0, token.getCharPositionInLine());
            Integer type;
            if (enumOffsets.contains(token.getStartIndex())) {
                type = 7; // Enum member, even if its spelling resembles a type or keyword.
            } else if (typeOffsets.contains(token.getStartIndex())) {
                type = 1;
            } else if (selectors.contains(token.getStartIndex())) {
                type = 6;
            } else {
                type = classifyToken(text);
            }
            if (type == null) continue;
            // LSP tokens cannot span lines unless the client explicitly supports it.
            String[] fragments = text.split("\n", -1);
            for (int i = 0; i < fragments.length; i++) {
                String fragment = fragments[i];
                if (fragment.endsWith("\r")) fragment = fragment.substring(0, fragment.length() - 1);
                if (!fragment.isEmpty()) collected.add(new RawToken(line + i, i == 0 ? startChar : 0,
                        fragment.length(), type));
            }
        }

        // Strictly sort: line first, then column; on equality, longer token first
        collected.sort(Comparator.comparingInt((RawToken t) -> t.line)
                .thenComparingInt(t -> t.startChar)
                .thenComparingInt(t -> -t.length));

        // Filter duplicates & overlaps
        List<RawToken> nonOverlapping = new ArrayList<>();
        int curLine = -1;
        int curEndChar = -1;

        for (RawToken t : collected) {
            if (t.line != curLine) {
                curLine = t.line;
                curEndChar = t.startChar + t.length;
                nonOverlapping.add(t);
            } else if (t.startChar >= curEndChar) {
                curEndChar = t.startChar + t.length;
                nonOverlapping.add(t);
            }
        }

        // Calculate relative deltas exactly according to LSP specification
        List<Integer> data = new ArrayList<>();
        int prevLine = 0;
        int prevChar = 0;

        for (RawToken t : nonOverlapping) {
            int deltaLine = t.line - prevLine;
            int deltaChar = (deltaLine == 0) ? (t.startChar - prevChar) : t.startChar;

            data.add(deltaLine);
            data.add(deltaChar);
            data.add(t.length);
            data.add(t.tokenType);
            data.add(0);

            prevLine = t.line;
            prevChar = t.startChar;
        }

        return CompletableFuture.completedFuture(new SemanticTokens(data));
    }

    private Integer classifyToken(String tokenText) {
        if (DSL_KEYWORDS.contains(tokenText) || JAVA_KEYWORDS.contains(tokenText)) {
            return 0; // Keyword
        }
        if (tokenText.startsWith("//") || tokenText.startsWith("/*")) {
            return 5; // Comment
        }
        if (tokenText.startsWith("\"") && tokenText.endsWith("\"")) {
            return 3; // String
        }
        if (tokenText.matches("\\d+(?:\\.\\d+|[lL])?")) {
            return 4; // Number
        }
        if (!tokenText.isEmpty() && Character.isUpperCase(tokenText.codePointAt(0)) && VernacNames.isIdentifier(tokenText)) {
            return 1; // Type
        }
        return null;
    }

    // ==========================================
    // 3. Autocompletion (Context-Aware)
    // ==========================================

    @Override
    public CompletableFuture<Either<List<CompletionItem>, CompletionList>> completion(CompletionParams position) {
        String uri = position.getTextDocument().getUri();
        String content = projects.text(uri);
        if (content == null || content.isEmpty()) {
            return CompletableFuture.completedFuture(Either.forLeft(List.of()));
        }

        var symbols = projects.complete(uri, position.getPosition());
        if (symbols != null && !symbols.isEmpty()) return CompletableFuture.completedFuture(Either.forLeft(symbols));

        Position pos = position.getPosition();
        String prefix = getPrefixUpToCursor(content, pos.getLine(), pos.getCharacter());

        List<CompletionItem> items = new ArrayList<>();

        if (uri.endsWith(".vernac") && addNativeBodyCompletions(items, prefix)) {
            return CompletableFuture.completedFuture(Either.forLeft(items));
        }
        if (symbols != null) return CompletableFuture.completedFuture(Either.forLeft(symbols));

        // Context A: After "for" in repositories -> Only aggregates
        if (addInboundAccessCompletions(items, prefix)) {
            return CompletableFuture.completedFuture(Either.forLeft(items));
        }

        if (prefix.matches("(?s).*\\brepository\\s+[\\p{L}\\p{N}\\p{M}_$]+\\s+for\\s+[\\p{L}\\p{N}\\p{M}_$]*$")) {
            addAggregateCompletions(items, content);
            return CompletableFuture.completedFuture(Either.forLeft(items));
        }

        // Context A2: After "listener Name on" -> Only declared events
        if (prefix.matches("(?s).*\\blistener\\s+[\\p{L}\\p{N}\\p{M}_$]+\\s+on\\s+[\\p{L}\\p{N}\\p{M}_$]*$")) {
            addEventCompletions(items, content);
            return CompletableFuture.completedFuture(Either.forLeft(items));
        }

        // Context C1: Inside a usecase { ... } block
        if (isInsideUseCaseBlock(prefix)) {
            addKeywordCompletion(items, "execute", "execute {\n    $0\n}");
            addKeywordCompletion(items, "execute vernac", "execute vernac {\n    $0\n}");
            addKeywordCompletion(items, "return", "return ${1:result};");
            return CompletableFuture.completedFuture(Either.forLeft(items));
        }
        // Context C2: Inside a repository { ... } block
        if (isInsideRepositoryBlock(prefix)) {
            addKeywordCompletion(items, "find cursor", "find cursor ${1:ResultList} ${2:methodName}(${3:params}) where ${4:field} = :${5:parameter} order by ${6:createdAt} desc, id asc;");
            addKeywordCompletion(items, "find offset", "find offset ${1:ResultList} ${2:methodName}(${3:params}) where ${4:field} = :${5:parameter} order by ${6:createdAt} desc, id asc counting;");
            addKeywordCompletion(items, "find", "find ${1:ResultCollection} ${2:methodName}(${3:params}) where ${4:field} = :${5:parameter} order by ${6:field};");
            return CompletableFuture.completedFuture(Either.forLeft(items));
        }

        // Context D: Top-level keywords
        addTopLevelCompletions(items);

        return CompletableFuture.completedFuture(Either.forLeft(items));
    }

    private boolean addNativeBodyCompletions(List<CompletionItem> items, String prefix) {
        var lexer = new VernacLexer(CharStreams.fromString(prefix));
        lexer.removeErrorListeners();
        var blocks = new ArrayDeque<Boolean>();
        var memberHead = new ArrayList<String>();
        String previous = "";
        boolean insideComment = false;
        for (Token token = lexer.nextToken(); token.getType() != Token.EOF; token = lexer.nextToken()) {
            String word = token.getText();
            if (token.getChannel() != Token.DEFAULT_CHANNEL) {
                insideComment = token.getType() == VernacLexer.LINE_COMMENT
                        && token.getStopIndex() + 1 == lexer.getInputStream().size();
                continue;
            }
            insideComment = false;
            if (word.equals("{")) {
                boolean bare = previous.equals("execute")
                        || previous.equals(")") && !memberHead.isEmpty()
                        && Set.of("read", "modify", "public", "private", "execute").contains(memberHead.getFirst());
                blocks.push(!previous.equals("java")
                        && (bare || previous.equals("vernac") || Boolean.TRUE.equals(blocks.peek())));
                memberHead.clear();
            } else if (word.equals("}") && !blocks.isEmpty()) {
                blocks.pop();
                memberHead.clear();
            } else if (word.equals(";")) {
                memberHead.clear();
            } else {
                memberHead.add(word);
            }
            previous = word;
        }
        if (insideComment || !Boolean.TRUE.equals(blocks.peek())) return false;
        addKeywordCompletion(items, "let", "let ${1:name} = ${0:expression}.");
        addKeywordCompletion(items, "let mut", "let mut ${1:name} = ${0:expression}.");
        addKeywordCompletion(items, "whileTrue:", "[${1:condition}] whileTrue: [\n    $0\n].");
        addKeywordCompletion(items, "whileFalse:", "[${1:condition}] whileFalse: [\n    $0\n].");
        addKeywordCompletion(items, "do:", "${1:collection} do: [${2:item} |\n    $0\n].");
        addKeywordCompletion(items, "Map key:value:", "Map key: ${1:KeyType} value: ${0:ValueType}");
        addKeywordCompletion(items, "Deque of:", "Deque of: ${0:ElementType}");
        addKeywordCompletion(items, "TextBuffer empty", "TextBuffer empty");
        addKeywordCompletion(items, "require", "require ${1:condition} else ${0:Rejection}.");
        addKeywordCompletion(items, "return", "return ${0:result}.");
        addKeywordCompletion(items, "if", "if ${1:condition} {\n    $0\n}");
        addKeywordCompletion(items, "match", "match ${1:optional} {\n    present ${2:value} => ${3:expression}\n    absent => ${0:alternative}\n}");
        addKeywordCompletion(items, "ifTrue:ifFalse:", "ifTrue: ${1:onTrue} ifFalse: ${0:onFalse}");
        addKeywordCompletion(items, "asDecimal", "asDecimal");
        addKeywordCompletion(items, "roundedTo:mode:", "roundedTo: ${1:2} mode: RoundingMode ${0:HALF_UP}");
        addKeywordCompletion(items, "dividedBy:scale:mode:", "dividedBy: ${1:divisor} scale: ${2:2} mode: RoundingMode ${0:HALF_UP}");
        addKeywordCompletion(items, "select:", "select: [${1:item} | ${0:predicate}]");
        addKeywordCompletion(items, "sumBy:", "sumBy: [${1:item} | ${0:amount}]");
        addKeywordCompletion(items, "anySatisfy:", "anySatisfy: [${1:item} | ${0:predicate}]");
        addKeywordCompletion(items, "collect:into:", "collect: [${1:item} | ${2:projection}] into: ${0:CollectionType}");
        addKeywordCompletion(items, "LocalDate fromIso:", "LocalDate fromIso: \"${0:2024-02-29}\"");
        addKeywordCompletion(items, "plusDays:", "plusDays: ${0:days}");
        addKeywordCompletion(items, "daysUntil:", "daysUntil: ${0:date}");
        addKeywordCompletion(items, "Duration ofDays:", "Duration ofDays: ${0:days}");
        return true;
    }

    private boolean addInboundAccessCompletions(List<CompletionItem> items, String prefix) {
        var lexer = new VernacLexer(CharStreams.fromString(prefix));
        lexer.removeErrorListeners();
        var tokens = new StringJoiner(" ");
        for (Token token = lexer.nextToken(); token.getType() != Token.EOF; token = lexer.nextToken()) {
            if (token.getType() == VernacLexer.LINE_COMMENT
                    && token.getStopIndex() + 1 == lexer.getInputStream().size()) return false;
            if (token.getChannel() == Token.DEFAULT_CHANNEL) {
                tokens.add(token.getType() == VernacLexer.STRING_LITERAL ? "<string>" : token.getText());
            }
        }
        var position = INBOUND_ACCESS_POSITION.matcher(tokens.toString());
        if (!position.find()) return false;
        String keywordPrefix = position.group(3);
        if (keywordPrefix != null && !"access".startsWith(keywordPrefix)) return false;
        if (position.group(1) == null || prefix.endsWith("access")) {
            addKeywordCompletion(items, "access", "access ${1|public,authenticated|};");
        } else {
            String modePrefix = position.group(2);
            for (String mode : List.of("public", "authenticated")) {
                if (modePrefix == null || mode.startsWith(modePrefix)) addKeywordCompletion(items, mode, mode);
            }
        }
        return true;
    }

    private String getPrefixUpToCursor(String content, int lineIndex, int charIndex) {
        String[] lines = content.split("\r?\n", -1);
        if (lineIndex < 0 || lineIndex >= lines.length) return "";

        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < lineIndex; i++) {
            sb.append(lines[i]).append("\n");
        }
        String currentLine = lines[lineIndex];
        if (charIndex >= 0 && charIndex <= currentLine.length()) {
            sb.append(currentLine, 0, charIndex);
        } else {
            sb.append(currentLine);
        }
        return sb.toString();
    }

    private boolean isInsideUseCaseBlock(String prefix) {
        int lastUseCase = prefix.lastIndexOf("usecase ");
        if (lastUseCase == -1) return false;
        int lastBraceOpen = prefix.lastIndexOf('{');
        int lastBraceClose = prefix.lastIndexOf('}');
        return lastBraceOpen > lastUseCase && lastBraceOpen > lastBraceClose;
    }

    private boolean isInsideRepositoryBlock(String prefix) {
        int lastRepo = prefix.lastIndexOf("repository ");
        if (lastRepo == -1) return false;
        int lastBraceOpen = prefix.lastIndexOf('{');
        int lastBraceClose = prefix.lastIndexOf('}');
        return lastBraceOpen > lastRepo && lastBraceOpen > lastBraceClose;
    }

    private void addAggregateCompletions(List<CompletionItem> items, String content) {
        Pattern pattern = Pattern.compile("\\baggregate\\s+(\\p{javaJavaIdentifierStart}\\p{javaJavaIdentifierPart}*)");
        Matcher matcher = pattern.matcher(content);

        while (matcher.find()) {
            String aggregateName = matcher.group(1);
            if (!VernacNames.isTypeName(aggregateName)) continue;
            CompletionItem item = new CompletionItem(aggregateName);
            item.setKind(CompletionItemKind.Class);
            item.setDetail("Vernac Aggregate Root");
            item.setInsertText(aggregateName);
            items.add(item);
        }
    }

    private void addTopLevelCompletions(List<CompletionItem> items) {
        addKeywordCompletion(items, "role", "role ${1:app.reader} {\n    permission ${2:Permissions.VIEW};\n    $0\n}");
        addKeywordCompletion(items, "permission", "permission ${1:Permissions} {\n    ${2:VIEW};\n    $0\n}");
        addKeywordCompletion(items, "term", "term ${1:Name} {\n    description \"${2:Meaning in this domain.}\";\n}");
        addKeywordCompletion(items, "access public", "access public;");
        addKeywordCompletion(items, "access authenticated", "access authenticated;");
        addKeywordCompletion(items, "adapter inbound mvc", "adapter ${1:Web} inbound mvc uses ${2:ReadPage} {\n    base \"/\";\n    error view \"problem\";\n    board {\n        GET \"/\";\n        execute ${3:readPage} { $0 }\n        render \"board\" model page;\n    }\n}");
        addKeywordCompletion(items, "namespace", "namespace ${1:com.example};");
        addKeywordCompletion(items, "import", "import ${1:package.Type};");
        addKeywordCompletion(items, "aggregate", "aggregate ${1:Name}[${2:IdType}](\n    $0\n);");
        addKeywordCompletion(items, "global aggregate", "global aggregate ${1:Name}[${2:IdType}](\n    $0\n);");
        addKeywordCompletion(items, "tenant aggregate", "tenant aggregate ${1:Name}[${2:IdType}](\n    $0\n);");
        addKeywordCompletion(items, "value", "value ${1:Name}(${2:Type} value);");
        addKeywordCompletion(items, "value (enum)", "value ${1:Name} = ${2:CONST1} | ${3:CONST2};");
        addKeywordCompletion(items, "entity", "entity ${1:Name}[${2:IdType}](\n    $0\n);");
        addKeywordCompletion(items, "event", "event ${1:Name}(${2:Type} value);");
        addKeywordCompletion(items, "recorded event", "recorded event ${1:Name}(${2:Payload});");
        addKeywordCompletion(items, "deferred listener", "deferred listener ${1:Name} on ${2:EventType} behavior {\n    execute { $0 }\n}");
        addKeywordCompletion(items, "listener", "synchronous listener ${1:Name} on ${2:EventType} behavior {\n    execute { $0 }\n}");
        addKeywordCompletion(items, "port", "port ${1:Name} {\n    $0\n}");
        addKeywordCompletion(items, "repository", "repository ${1:Name} for ${2:Aggregate} {\n    $0\n}");
        addKeywordCompletion(items, "id", "id ${1:Name}Id;");
        addKeywordCompletion(items, "usecase", "usecase ${1:Name}(${2:params}) behavior {\n    execute {\n        $0\n    }\n}");
        addKeywordCompletion(items, "usecase (paged)", "usecase ${1:Name}(${2:params}) returns (counted offset ${3:ValueList} ${4:page}) uses ${5:Repository} behavior {\n    execute {\n        $0\n    }\n}");
        addKeywordCompletion(items, "service", "service ${1:Name} behavior {\n    public ${2:void} ${3:operation}(${4:params}) {\n        $0\n    }\n}");
    }

    private void addKeywordCompletion(List<CompletionItem> list, String label, String insertSnippet) {
        CompletionItem item = new CompletionItem(label);
        item.setKind(CompletionItemKind.Keyword);
        item.setInsertText(insertSnippet);
        item.setInsertTextFormat(InsertTextFormat.Snippet);
        list.add(item);
    }

    @Override
    public CompletableFuture<CompletionItem> resolveCompletionItem(CompletionItem unresolved) {
        return CompletableFuture.completedFuture(unresolved);
    }

    // ==========================================
    // 4. Hover
    // ==========================================

    @Override
    public CompletableFuture<Hover> hover(HoverParams params) {
        String documentation=projects.hover(params.getTextDocument().getUri(),params.getPosition());
        MarkupContent content = new MarkupContent(MarkupKind.MARKDOWN, documentation.isEmpty()?"**Vernac Domain Model**":documentation);
        return CompletableFuture.completedFuture(new Hover(content));
    }

    // ==========================================
    // 5. Go to Definition
    // ==========================================

    @Override
    public CompletableFuture<Either<List<? extends Location>, List<? extends LocationLink>>> definition(DefinitionParams params) {
        return CompletableFuture.completedFuture(Either.forLeft(
                projects.definition(params.getTextDocument().getUri(), params.getPosition())));
    }

    // ==========================================
    // Internal Helper Structures
    // ==========================================

    private void addEventCompletions(List<CompletionItem> items, String content) {
        Pattern pattern = Pattern.compile("\\b(?:recorded\\s+)?event\\s+(\\p{javaJavaIdentifierStart}\\p{javaJavaIdentifierPart}*)");
        Matcher matcher = pattern.matcher(content);

        while (matcher.find()) {
            String eventName = matcher.group(1);
            if (!VernacNames.isTypeName(eventName)) continue;
            CompletionItem item = new CompletionItem(eventName);
            item.setKind(CompletionItemKind.Event);
            item.setDetail("Vernac Domain Event");
            item.setInsertText(eventName);
            items.add(item);
        }
    }

    private static class RawToken {
        final int line;
        final int startChar;
        final int length;
        final int tokenType;

        RawToken(int line, int startChar, int length, int tokenType) {
            this.line = line;
            this.startChar = startChar;
            this.length = length;
            this.tokenType = tokenType;
        }
    }
}
