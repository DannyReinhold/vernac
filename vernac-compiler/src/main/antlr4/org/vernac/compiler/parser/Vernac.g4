grammar Vernac;

@parser::members {
    private boolean allowImplicitJava;

    public void allowImplicitJavaForMigration() {
        allowImplicitJava = true;
    }

    private void requireJavaMarker(Token marker, Token open, String syntax) {
        if (!allowImplicitJava && marker == null) {
            Token first = open;
            if ("{".equals(open.getText())) {
                for (int index = open.getTokenIndex() + 1; index < _input.index(); index++) {
                    var candidate = _input.get(index);
                    if (candidate.getChannel() != Token.DEFAULT_CHANNEL) continue;
                    first = candidate;
                    break;
                }
            }
            String loopHint = switch (first.getText()) {
                case "while" -> " For a Vernac loop, write '[condition] whileTrue: [ ... ].' or use whileFalse:.";
                case "for" -> " For a Vernac loop, write 'items do: [item | ... ].'.";
                default -> "";
            };
            notifyErrorListeners(loopHint.isEmpty() ? open : first,
                    "Use Vernac syntax or mark Java explicitly with " + syntax + "." + loopHint
                    + " For older sources, run vernac migrate-java-bodies --preview <source-root>.", null);
        }
    }
}

applicationDefinition
    : 'application' name=qualifiedName '{' applicationEntry* '}' EOF
    ;
tenancyDeclaration : 'tenancy' 'explicit' ';' ;
authorizationDeclaration : 'authorization' 'explicit' ';' ;

applicationEntry
    : tenancyDeclaration
    | authorizationDeclaration
    | 'activate' moduleName=qualifiedName ';'
    | 'bind' port=qualifiedName ('to' adapter=qualifiedName | 'from' 'configuration' property=STRING_LITERAL) ';'
    ;

moduleDefinition
    : 'module' name=qualifiedName '{' (moduleExport | tenancyDeclaration)* '}' EOF
    ;
moduleExport : 'export' exportedType=qualifiedName ';' ;

compilationUnit
    : namespaceDeclaration importDeclaration* topLevelDeclaration* EOF
    ;

migrationCompilationUnit
    : namespaceDeclaration importDeclaration* (testSuite+ | topLevelDeclaration*) EOF
    ;

testCompilationUnit
    : namespaceDeclaration importDeclaration* testSuite+ EOF
    ;

testSuite
    : 'suite' name=typeName ('profile' profileName=qualifiedNameSegment)? ('using' configuration=qualifiedName)? '{' testScenario+ '}'
    ;

testScenario
    : 'scenario' name=methodName '{' testStep* testAssertion (testStep | testAssertion)* '}'
    ;

testStep
    : 'given' fixture=variableName '=' (value=testExpression | 'bean' beanType=qualifiedName ('named' beanName=STRING_LITERAL)?) ';'
    | 'when' 'request' endpoint=qualifiedName '(' (testBinding (',' testBinding)*)? ')' (csrf='csrf')? ';'
    | 'when' (result=variableName '=')? 'invoke' operation=qualifiedName '(' testArguments? ')'
        ('is' ('error' businessError=STRING_LITERAL | authorizationFailure=qualifiedNameSegment) | 'rejects' expectedRejection=typeName)? ';'
    | 'when' (result=variableName '=')? '(' keywordAction=keywordExpression ')' ('rejects' expectedRejection=typeName)? ';'
    | 'when' (result=variableName '=')? receiver=variableName '.' action=methodName '(' testArguments? ')' ('rejects' expectedRejection=typeName)? ';'
    ;

testBinding
    : name=variableName '=' (value=testExpression | listMarker='[' repeatedArguments=testArguments? ']')
    ;

testAssertion
    : 'expect' '(' predicate=keywordExpression ')' ';'
    | 'expect' 'status' responseStatus=INT_LITERAL ';'
    | 'expect' 'body' 'contains' responseText=STRING_LITERAL ';'
    | 'expect' 'header' responseHeader=STRING_LITERAL 'equals' headerValue=testExpression ';'
    | 'expect' 'redirect' 'to' redirectAssertion=qualifiedName '(' (testBinding (',' testBinding)*)? ')' ';'
    | 'expect' 'action' actionEndpoint=qualifiedName '(' (testBinding (',' testBinding)*)? ')' 'is' actionPresence=('present' | 'absent') ';'
    | 'expect' 'emitted' eventType=qualifiedName ('with' eventField=variableName 'equals' eventValue=testExpression)? 'count' eventCount=INT_LITERAL ';'
    | 'expect' 'calls' 'to' portMethod=qualifiedName 'count' portCount=INT_LITERAL ';'
    | 'expect' actual=testExpression ('equals' expected=testExpression | 'is' outcome=('present' | 'absent' | 'invalid')) ';'
    ;

testArguments
    : testExpression (',' testExpression)*
    ;

testExpression
    : factory=qualifiedName '(' testArguments? ')'
    | sign='-'? literal=(INT_LITERAL | LONG_LITERAL | DECIMAL_LITERAL)
    | literal=(STRING_LITERAL | BOOLEAN_LITERAL | 'true' | 'false')
    | reference=qualifiedName
    ;

namespaceDeclaration
    : 'namespace' qualifiedName ';'
    ;

importDeclaration
    : 'import' qualifiedName ('.' '*')? ';'
    ;

termDefinition : 'term' (name=qualifiedNameSegment | label=STRING_LITERAL) '{' termEntry* '}' ';'? ;
termEntry : kind=('description' | 'example' | 'note') text=STRING_LITERAL ';' ;

topLevelDeclaration
    : termDefinition
    | webViewDefinition
    | idDeclaration
    | valueDefinition
    | eventDefinition
    | aggregateDefinition
    | entityDefinition
    | portDefinition
    | inboundHttpAdapterDefinition
    | outboundAdapterDefinition
    | repositoryDefinition
    | usecaseDefinition
    | permissionDefinition
    | roleDefinition
    | domainServiceDefinition
    | listenerDefinition
    ;

// ==========================================
// 0. Identifier Types
// ==========================================
idDeclaration
    : 'id' name=typeName (collectionDefinition (',' collectionDefinition)*)? ';'?
    ;

// ==========================================
// 1. Value Objects & Enums
// ==========================================
valueDefinition
    : 'value' name=typeName (
        '(' parameterList? ')' ( 'validates' validationBlock )?
      | '=' enumConstantList
      )
      behaviorBlock?
      (collectionDefinition (',' collectionDefinition)*)?
      ';'?
    ;

enumConstantList
    : enumConstant ( '|' enumConstant )*
    ;

enumConstant
    : name=qualifiedNameSegment
    ;

collectionDefinition
    : kind=('list' | 'set') collectionName=typeName? behaviorBlock?
    ;

behaviorBlock
    : 'behavior' '{' javaImports? behaviorMethod* '}'
    ;

javaImports
    : 'java' 'imports' '{' (qualifiedName ';')* '}'
    ;

behaviorMethod
    : (visibility=('public' | 'private') | effect=('read' | 'modify')) returnType=type name=methodName '(' parameterList? ')'
      ( javaLanguage='java' javaOpen='{' rawJavaBlock '}'
      | 'implemented' 'by' implementation=qualifiedName ';'
      | nativeBehaviorBody
      | javaOpen='{' rawJavaBlock '}'
        {requireJavaMarker(null, $javaOpen, "java { ... }");} )
    ;

nativeBehaviorBody
    : 'vernac'?
      '{' nativeBehaviorStatement+ '}'
    ;

nativeStatementBlock : '{' nativeBehaviorStatement* '}' ;

nativeBehaviorStatement
    : 'let' mutableLocal='mut'? local=variableName '=' initializer=keywordExpression '.'
    | 'require' predicate=keywordExpression 'else' rejection=typeName '.'
    | 'return' (absentResult='absent' | result=keywordExpression) '.'
    | 'if' condition=keywordExpression onTrue=nativeStatementBlock ('else' onFalse=nativeStatementBlock)?
    | '[' loopCondition=keywordExpression ']' loopSelector=('whileTrue' | 'whileFalse') ':'
      loopOpen='[' loopBody+=nativeBehaviorStatement* loopClose=']' '.'
    | loopCollection=keywordDisjunction iterationSelector='do' ':' '[' loopElement=variableName iterationPipe='|'
      iterationBody+=nativeBehaviorStatement* iterationClose=']' '.'
    | localTarget=variableName '=' localValue=keywordExpression '.'
    | receiver=variableName target=variableName '=' (cleared='absent' | assigned=keywordExpression) '.'
    | send=keywordExpression '.'
    ;

validationBlock
    : '{' validationStatement* '}'
    ;

validationStatement
    : 'require' javaLanguage='java'? javaOpen='(' condition=expression (',' message=STRING_LITERAL)? ')' ';'
      {requireJavaMarker($javaLanguage, $javaOpen, "require java (...)");}
    | 'require' predicate=keywordExpression 'else' rejection=typeName ('.' | ';')
    ;

// ==========================================
// 2. Domain events
// ==========================================
eventDefinition
    : recorded='recorded'? 'event' name=typeName '(' parameterList? ')'
      ('validates' validationBlock)? ';'?
    ;

// ==========================================
// 3. Aggregates & Entities
// ==========================================
aggregateDefinition
    : classification=('global' | 'tenant')? 'aggregate' name=typeName '[' idReference ']' '(' parameterList? ')'
      ( 'validates' validationBlock )?
      behaviorBlock?
      (collectionDefinition (',' collectionDefinition)*)?
      ';'?
    ;

idReference
    : idType=type
    ;

entityDefinition
    : 'entity' name=typeName '[' idReference ']' '(' parameterList? ')'
      ( 'validates' validationBlock )?
      behaviorBlock?
      (collectionDefinition (',' collectionDefinition)*)?
      ';'?
    ;

// ==========================================
// 4. Ports (Outbound Adapters & Mapping)
// ==========================================
portDefinition
    : 'port' name=typeName '{' portMethodDefinition* '}'
    ;

outboundAdapterDefinition
    : 'adapter' name=typeName 'implements' portType=type
      ('uses' dependencies+=parameter (',' dependencies+=parameter)*)?
      '{' configurationBlock? (schemaDefinition | mappingDefinition)*
      ('behavior' '{' javaImports? javaUses? serviceMethod* '}' | restBlock)
      (schemaDefinition | mappingDefinition)* '}' ';'?
    ;

inboundHttpAdapterDefinition
    : 'adapter' name=typeName 'inbound' transport=('http' | 'mvc')
      ('uses' dependencies+=parameter (',' dependencies+=parameter)*)?
      '{' ('base' base=STRING_LITERAL ';' ('access' accessMode=('public' | 'authenticated') ';')?
          | 'access' accessMode=('public' | 'authenticated') ';' ('base' base=STRING_LITERAL ';')?)?
      ('error' 'view' (errorView=STRING_LITERAL | generatedError=typeName) ';')?
      (inboundEndpoint | schemaDefinition | mappingDefinition)*
      inboundErrorPolicy? '}' ';'?
    ;
webViewDefinition
    : 'view' name=typeName '(' webViewParameter? ')' '{' 'page' title=STRING_LITERAL ('layout' layout=variableName)? ('theme' theme=STRING_LITERAL)? '{' webViewElement* '}' '}'
    | component='component' name=typeName '(' webViewParameter ')' webViewGroup
    ;
webViewParameter : modelType=pageType name=variableName ;
webViewElement
    : 'include' componentName=typeName '(' path=qualifiedName ')' (';' | '{' webSlotFill+ '}')
    | slot='slot' slotName=variableName (';' | webViewGroup)
    | 'group' tag=variableName 'style' style=variableName webViewGroup
    | 'copy' tag=variableName 'style' style=variableName (literal=STRING_LITERAL | path=qualifiedName) ';'
    | 'count' path=qualifiedName 'style' style=variableName ';'
    | 'heading' literal=STRING_LITERAL ';'
    | 'text' (literal=STRING_LITERAL | path=qualifiedName) ';'
    | 'list' path=qualifiedName 'as' item=variableName ('style' style=variableName)? webViewGroup ('empty' webViewGroup)?
    | conditional='when' path=qualifiedName 'is' (constant=typeName | booleanValue=('true' | 'false')) webViewGroup ('otherwise' webViewGroup)?
    | pagination='pagination' path=qualifiedName 'at'
      (route=STRING_LITERAL ('style' style=variableName)? ';'
      | adapter=typeName '.' endpoint=methodName 'using' pageBinding=variableName
         ('style' style=variableName)? ('{' webPathBinding* webQueryBinding* '}' | ';'))
    | link='link' literal=STRING_LITERAL 'to'
      (route=STRING_LITERAL ('style' style=variableName)? ';'
      | adapter=typeName '.' endpoint=methodName ('style' style=variableName)?
        ('{' webPathBinding* webQueryBinding* '}' | ';'))
    | 'form' 'submit' adapter=typeName '.' endpoint=methodName ('style' style=variableName)? '{' webPathBinding* webQueryBinding* webFormElement* '}'
    ;
webSlotFill : 'fill' name=variableName webViewGroup ;
webPathBinding : 'path' field=variableName '<-' value=qualifiedName ';' ;
webQueryBinding : 'query' field=variableName '<-' value=qualifiedName ';' ;
webViewGroup : '{' webViewElement* '}' ;
webFormElement
    : kind='rows' field=variableName 'label' literal=STRING_LITERAL ('initial' initial=qualifiedName)? '{' webRowColumn+ '}'
    | kind=('textField' | 'textarea' | 'inputField') field=variableName
      ('as' inputType=variableName)? 'label' literal=STRING_LITERAL
      ('placeholder' placeholder=STRING_LITERAL)? ('maxLength' maxLength=INT_LITERAL)?
      ('rows' rows=INT_LITERAL)? ('initial' initial=qualifiedName)? ';'
    | kind='fileField' filePart=STRING_LITERAL 'label' literal=STRING_LITERAL ';'
    | kind='checkbox' field=variableName 'label' literal=STRING_LITERAL ('initial' initial=qualifiedName)? ';'
    | kind='hiddenField' field=variableName 'initial' initial=qualifiedName ';'
    | kind=('selectField' | 'radioGroup' | 'multiSelect' | 'checkboxGroup') field=variableName 'label' literal=STRING_LITERAL
      ('initial' initial=qualifiedName)? '{'
      (webFormOption+ | 'options' choices=qualifiedName 'value' optionValue=qualifiedName 'label' optionLabel=qualifiedName ';')
      '}'
    | kind='button' literal=STRING_LITERAL ('variant' variant=variableName)? ('send' field=variableName 'value' submitValue=STRING_LITERAL)? ';'
    ;
webRowColumn : 'field' name=qualifiedName 'label' literal=STRING_LITERAL ';' ;
webFormOption : 'option' wire=STRING_LITERAL 'label' literal=STRING_LITERAL ';' ;

inboundEndpoint
    : name=methodName '{' verb=('GET' | 'POST' | 'PUT' | 'PATCH' | 'DELETE') route=STRING_LITERAL ';'
      inboundBinding* ('body' bodyType=type ';')? inboundUpload?
      ('execute' dependency=variableName '{' executeArguments+=mappingAssignment* '}')?
      ('respond' status=INT_LITERAL (responseType=type 'using' responseMapping=methodName)? ';'
       | 'export' (attachment=STRING_LITERAL | attachmentName=variableName) 'from' contentField=variableName (binary='binary')? ';'
       | 'render' (fragmentMarker='fragment'? (view=STRING_LITERAL | generatedView=typeName)) ('model' modelName=variableName ('as' viewModelType=type 'using' viewModelMapping=methodName)?)? ('status' renderStatus=INT_LITERAL)? ';'
       | 'redirect' (redirect=STRING_LITERAL
           | ('when' redirectCondition=qualifiedName 'equals' redirectValue=STRING_LITERAL 'then')?
             redirectEndpoint=qualifiedName ('{' redirectArguments+=mappingAssignment+ '}')?
             ('otherwise' redirectFallback=qualifiedName ('{' fallbackArguments+=mappingAssignment+ '}')?)?) (htmx='htmx')? ('message' notice=STRING_LITERAL)? ';')
      ('on' 'absent' ('respond' absentStatus=INT_LITERAL
       | 'render' absentView=STRING_LITERAL 'status' absentStatus=INT_LITERAL) ';')? inboundErrorPolicy? '}'
    ;
inboundUpload
    : 'upload' part=STRING_LITERAL 'maxBytes' maximum=INT_LITERAL
      'reserve' dependency=variableName '{' mappingAssignment* '}' 'version' field=variableName ';'
    ;
inboundErrorPolicy
    : 'errors' ('implemented' 'by' implementation=qualifiedName ';'
      | '{' inboundErrorRule+ ('otherwise' 'default' ';')? '}')
    ;
inboundErrorRule
    : 'when' inboundErrorSelector 'then'
      ('respond' status=INT_LITERAL | 'render' (fragmentMarker='fragment'? (view=STRING_LITERAL | generatedView=typeName)) 'status' status=INT_LITERAL
       | 'redisplay' reload=methodName 'status' status=INT_LITERAL)
      (code=STRING_LITERAL message=STRING_LITERAL ('message' 'key' messageKey=STRING_LITERAL)?)? ('field' errorFields+=variableName)* ';'
    ;
inboundErrorSelector
    : 'rejection' rejectionCode=qualifiedName
    | 'is' 'error' exactCode=STRING_LITERAL
    | 'integration' responsibility=('local' | 'remote' | 'unknown') category=variableName
    | 'invalid' ('request' | 'cursor')
    | 'validation'
    | 'not' 'found'
    | 'optimistic' 'conflict'
    | 'domain' 'rejection'
    ;
inboundBinding
    : sensitive='sensitive'? kind=('path' | 'query' | 'header' | 'form') (('many' | rows='rows') maximum=INT_LITERAL)? valueType=type name=variableName?
      ('named' externalName=STRING_LITERAL)? ('default' defaultValue=STRING_LITERAL)? (blankAbsent='blank' 'absent')? ';'
    ;

configurationBlock
    : 'configuration' '{' configurationEntry+ '}'
    ;
configurationEntry
    : configType=qualifiedName name=variableName 'from' property=STRING_LITERAL ';'
    ;

restBlock
    : 'rest' '{' 'client' client=variableName ';' 'base' base=variableName ';' restOperation* '}'
    ;
restOperation
    : returnType=type name=methodName '(' parameterList? ')' '{'
      verb=('GET' | 'POST' | 'PUT' | 'PATCH' | 'DELETE') route=STRING_LITERAL ';'
      restBinding*
      ('body' '<-' requestPath=qualifiedName 'using' requestMapping=methodName ';')?
      ('response' responseType=type 'using' responseMapping=methodName ';')?
      ('on' absentStatus=INT_LITERAL 'absent' ';')?
      ('errors' ('implemented' 'by' errorImplementation=qualifiedName ';' | restErrors))?
      '}'
    ;
restErrors
    : '{' ('response' errorType=type ';')? restErrorRule+ ('otherwise' 'default' ';')? '}'
    ;
restErrorRule
    : 'when' restErrorOr 'then' restErrorAction ';'
    ;
restErrorOr : restErrorAnd ('or' restErrorAnd)* ;
restErrorAnd : restErrorNot ('and' restErrorNot)* ;
restErrorNot : 'not' restErrorNot | '(' restErrorOr ')' | restErrorPredicate ;
restErrorPredicate
    : field=qualifiedName (operator=('=' | '!=' | '<' | '<=' | '>' | '>=') restErrorLiteral
      | 'is' presence=('absent' | 'present'))
    ;
restErrorLiteral : STRING_LITERAL | booleanValue=('true' | 'false') | '-'? (INT_LITERAL | DECIMAL_LITERAL) ;
restErrorAction
    : 'reject' code=qualifiedName message=STRING_LITERAL
    | 'fail' responsibility=('local' | 'remote' | 'unknown') category=qualifiedName message=STRING_LITERAL
    ;
restBinding
    : kind=('path' | 'query' | 'header') target=STRING_LITERAL '<-' source=qualifiedName ';'
    ;

mappingDefinition
    : 'mapping' name=methodName ':' targetType=pageType '<-' sourceType=pageType
      ('{' (mappingAssignment* | 'return' computed=keywordExpression '.' | javaImports? 'java' '{' rawJavaBlock '}') '}'
       | 'implemented' 'by' implementation=qualifiedName ';')
    ;
mappingAssignment
    : target=variableName '<-' path=qualifiedName ('using' mapper=methodName)? ';'
    ;

schemaDefinition
    : 'schema' name=typeName ('naming' strategy=variableName)? '(' (schemaField (',' schemaField)*)? ')' ';'
    ;

schemaField
    : patch='patch'? fieldType=pageType name=variableName? ('named' externalName=STRING_LITERAL)?
      ('absent' 'as' explicitNull='null')?
    ;

javaUses
    : 'java' 'uses' '{' (dependencies+=parameter ';')* '}'
    ;

portMethodDefinition
    : returnType=type name=methodName '(' parameterList? ')' ';'
    ;

// ==========================================
// 5. Repositories
// ==========================================
repositoryDefinition
    : 'repository' (name=typeName)? 'for' aggregateName=typeName '{'
        repositoryFindMethod*
      '}' ';'?
    ;

repositoryFindMethod
    : 'find' pagination=('offset' | 'cursor')? returnType=type name=qualifiedNameSegment '(' parameterList? ')'
      ('select' selectedFields+=qualifiedName (',' selectedFields+=qualifiedName)*)?
      ('where' repositoryExpression)?
      ('order' 'by' repositoryOrder (',' repositoryOrder)*)? counting='counting'? ';'
    ;

repositoryExpression : repositoryAnd ('or' repositoryAnd)* ;
repositoryAnd : repositoryNot ('and' repositoryNot)* ;
repositoryNot : 'not' repositoryNot | '(' repositoryExpression ')' | repositoryPredicate ;
repositoryPredicate
    : field=qualifiedName ((operator=('=' | '!=' | '<' | '<=' | '>' | '>=' | 'like' | 'contains') | operator=('starts' | 'ends') 'with') ':' parameterName=variableName (guarded='when' 'present')?
        | 'is' presence=('absent' | 'present'))
    ;
repositoryOrder
    : field=qualifiedName direction=('asc' | 'desc')?
    ;

// ==========================================
// 6. Use Cases
// ==========================================
permissionDefinition
    : 'permission' name=typeName '{' (members+=qualifiedNameSegment ';')* '}' ';'?
    ;
roleDefinition : 'role' name=qualifiedName '{' (permissionRequirement ';')* '}' ';'? ;
requiresClause : 'requires' authorizationRequirement ;
authorizationRequirement
    : 'public'
    | 'authenticated'
    | permissionRequirement
    | authorizationGroup
    ;
permissionRequirement : 'permission' key=qualifiedName ('on' resource=variableName)? ;
authorizationGroup : kind=('all' | 'any') '{' authorizationChild* '}' ;
authorizationChild : permissionRequirement ';' | authorizationGroup ;

usecaseDefinition
    : 'usecase' name=typeName '(' inputs=parameterList? ')'
      ('returns' (resultType=pageType | '(' results=resultParameterList ')'))?
      requiresClause?
      ('uses' dependencies+=parameter (',' dependencies+=parameter)*)?
      ('validates' validationBlock)?
      'behavior' '{' javaImports? usecaseBehaviorMember* '}' ';'?
    ;
usecaseBehaviorMember
    : 'execute' (javaLanguage='java' javaOpen='{' rawJavaBlock '}'
      | 'implemented' 'by' implementation=qualifiedName ';'
      | nativeBehaviorBody
      | javaOpen='{' rawJavaBlock '}'
        {requireJavaMarker(null, $javaOpen, "java { ... }");})
    | behaviorMethod
    ;

// ==========================================
// 7. Domain Services
// ==========================================
domainServiceDefinition
    : 'service' name=typeName
      ('uses' dependencies+=parameter (',' dependencies+=parameter)*)?
      'behavior' '{' javaImports? serviceMethod* '}' ';'?
    ;

serviceMethod
    : visibility=('public' | 'private') returnType=type name=methodName '(' parameterList? ')'
      ('validates' validationBlock)?
      (javaLanguage='java' javaOpen='{' rawJavaBlock '}'
      | nativeBehaviorBody
      | javaOpen='{' rawJavaBlock '}'
        {requireJavaMarker(null, $javaOpen, "java { ... }");}
      | 'implemented' 'by' implementation=qualifiedName ';')
    ;

// ==========================================
// 8. Event Listeners
// ==========================================
listenerDefinition
    : deliveryMode=('synchronous' | 'deferred') 'listener' name=typeName 'on' eventType=type
      ('uses' dependencies+=parameter (',' dependencies+=parameter)*)?
      'behavior' '{' javaImports? usecaseBehaviorMember* '}' ';'?
    ;

// ==========================================
// Gemeinsame Regeln & Ausdrücke
// ==========================================
parameterList
    : parameter (',' parameter)*
    ;

parameter
    : (isMut='mut' | isUnique='unique')* paramType=type (name=variableName)? ('references' referenceTarget=qualifiedName)?
    ;

type
    : rawType=qualifiedName ('<' typeArguments '>')? isOptional='?'?
    ;

pageType : (counted='counted' 'offset' | pageMode=('offset' | 'cursor'))? type ;
resultParameterList : resultParameter (',' resultParameter)* ;
resultParameter : isMut='mut'? paramType=pageType name=variableName? ;

typeArguments
    : type (',' type)*
    ;

// Vernac keywords are contextual in qualified names. Java validity is checked semantically.
qualifiedName
    : qualifiedNameSegment ('.' qualifiedNameSegment)*
    ;

qualifiedNameSegment
    : 'whileTrue' | 'whileFalse' | 'do' | uiName | 'let' | 'bean' | 'htmx' | 'vernac' | 'rejects' | 'match' | 'suite' | 'scenario' | 'given' | 'expect' | 'equals' | 'invoke' | 'emitted' | 'count' | 'calls' | 'profile' | 'csrf' | 'action'
    | 'role' | 'authorization' | 'permission' | 'requires' | 'authenticated' | 'all' | 'any'
    | 'tenant' | 'global' | 'tenancy' | 'explicit' | 'unique' | 'references'
    | 'access' | 'mvc' | 'render' | 'fragment' | 'key' | 'redirect' | 'redisplay' | 'model' | 'form' | 'error' | 'view' | 'message' | 'sensitive' | 'page' | 'layout' | 'theme' | 'text' | 'pagination' | 'at' | 'link' | 'component' | 'include' | 'heading' | 'empty' | 'submit' | 'textField' | 'label' | 'button' | 'variant'
    | 'term' | 'description' | 'example' | 'note' | 'application' | 'activate' | 'bind' | 'to' | 'module' | 'export' | 'rejection' | 'integration' | 'invalid' | 'request' | 'validation' | 'found' | 'optimistic' | 'conflict' | 'domain' | 'counted' | 'cursor' | 'offset' | 'counting' | 'inbound' | 'http' | 'respond' | 'when' | 'then' | 'otherwise' | 'default' | 'reject' | 'fail' | 'local' | 'remote' | 'unknown' | 'status' | 'client' | 'base' | 'body' | 'response' | 'errors' | 'path' | 'query' | 'header'
    | IDENTIFIER
    | BOOLEAN_LITERAL
    | 'null'
    | 'DELETE'
    | 'GET'
    | 'PATCH'
    | 'POST'
    | 'PUT'
    | 'adapter'
    | 'aggregate'
    | 'as'
    | 'by'
    | 'configuration' | 'using' | 'naming' | 'named' | 'patch' | 'as' | 'null' | 'implements' | 'read' | 'modify' | 'behavior' | 'java' | 'imports' | 'implemented' | 'by' | 'collection'
    | 'list'
    | 'set'
    | 'custom'
    | 'else'
    | 'emit'
    | 'entity'
    | 'event'
    | 'find'
    | 'for'
    | 'from'
    | 'id'
    | 'if'
    | 'import'
    | 'internal'
    | 'invariant'
    | 'listener'
    | 'recorded'
    | 'synchronous'
    | 'deferred'
    | 'on'
    | 'load'
    | 'mapping'
    | 'memory'
    | 'mut'
    | 'namespace'
    | 'outbox'
    | 'package'
    | 'port'
    | 'private'
    | 'public'
    | 'repository'
    | 'returns' | 'uses' | 'execute' | 'or' | 'not' | 'where' | 'and' | 'order' | 'asc' | 'desc' | 'is' | 'absent' | 'present' | 'like' | 'contains' | 'starts' | 'ends' | 'with'
    | 'require'
    | 'rest'
    | 'return'
    | 'save'
    | 'schema'
    | 'service'
    | 'switch'
    | 'throw'
    | 'throws'
    | 'to'
    | 'try'
    | 'use'
    | 'usecase'
    | 'validates'
    | 'value'
    | 'while'
    ;

rawJavaBlock
    : rawJavaToken*
    ;

rawJavaToken
    : '{' rawJavaBlock '}'
    | ~('{' | '}')
    ;

expression
    : expression ( '&&' | '||' | '==' | '!=' | '<=' | '>=' | '<' | '>' ) expression
    | expression ( '+' | '-' | '*' | '/' ) expression
    | '!' expression
    | expression '.' variableName ( '(' argumentList? ')' )?
    | primaryExpression
    ;

// Shared expression grammar for opt-in interpreted Vernac.
keywordExpressionInput : keywordExpression EOF ;

keywordExpression
    : keywordDisjunction (keywordSelectorPart ':' keywordDisjunction)*
    ;

keywordDisjunction : keywordConjunction ('||' keywordConjunction)* ;
keywordConjunction : keywordEquality ('&&' keywordEquality)* ;
keywordEquality : keywordComparison (('==' | '!=') keywordComparison)* ;
keywordComparison : keywordSum (('<' | '<=' | '>' | '>=') keywordSum)* ;
keywordSum : keywordProduct (('+' | '-') keywordProduct)* ;
keywordProduct : keywordPrefix (('*' | '/' | '%') keywordPrefix)* ;
keywordPrefix : ('!' | '-') keywordPrefix | unaryMessage ;
unaryMessage : keywordPrimary keywordSelectorPart* ;
keywordSelectorPart : methodName | 'emit' | 'from' | 'by' | 'set' ;
keywordPrimary
    : 'match' subject=keywordExpression '{'
      ('present' binding=variableName '=>' onPresent=keywordExpression ','?
       'absent' '=>' onAbsent=keywordExpression
       | 'set' binding=variableName '=>' onPresent=keywordExpression ','?
         clearArm=IDENTIFIER {$clearArm.text.equals("clear")}? '=>' onClear=keywordExpression ','?
         unchangedArm=IDENTIFIER {$unchangedArm.text.equals("unchanged")}? '=>' onAbsent=keywordExpression) '}'
    | '[' blockBinding=variableName '|' blockBody=keywordExpression ']'
    | listenerInput='event'
    | variableName
    | STRING_LITERAL
    | INT_LITERAL
    | LONG_LITERAL
    | DECIMAL_LITERAL
    | BOOLEAN_LITERAL
    | 'true'
    | 'false'
    | '(' keywordExpression ')'
    ;

primaryExpression
    : variableName ( '(' argumentList? ')' )?
    | STRING_LITERAL
    | INT_LITERAL
    | DECIMAL_LITERAL
    | BOOLEAN_LITERAL
    | 'null'
    | '(' expression ')'
    ;

argumentList
    : expression (',' expression)*
    ;

// ==========================================
// Spezifische Namens-Kategorien
// ==========================================
typeName
    : 'whileTrue' | 'whileFalse' | 'do' | uiName | 'let' | 'bean' | 'htmx' | 'vernac' | 'rejects' | 'match' | IDENTIFIER | 'unique' | 'references'
    ;

uiName
    : 'group' | 'style' | 'copy' | 'placeholder' | 'maxLength'
    | 'select' | 'textarea' | 'inputField' | 'rows' | 'initial' | 'checkbox' | 'hiddenField'
    | 'selectField' | 'radioGroup' | 'option' | 'options' | 'blank' | 'many' | 'multiSelect' | 'checkboxGroup' | 'slot' | 'fill'
    | 'send' | 'field' | 'binary' | 'fileField' | 'upload' | 'maxBytes' | 'reserve' | 'version'
    ;

methodName
    : 'whileTrue' | 'whileFalse' | 'do' | 'let' | 'bean' | 'htmx' | 'vernac' | 'rejects' | 'match' | 'suite' | 'scenario' | 'given' | 'expect' | 'equals' | 'invoke' | 'emitted' | 'count' | 'calls' | 'profile' | 'csrf' | 'action'
    | 'role' | 'authorization' | 'permission' | 'requires' | 'authenticated' | 'all' | 'any'
    | 'tenant' | 'global' | 'tenancy' | 'explicit' | 'unique' | 'references'
    | 'access' | 'mvc' | 'render' | 'fragment' | 'key' | 'redirect' | 'redisplay' | 'model' | 'form' | 'error' | 'view' | 'message' | 'sensitive' | 'page' | 'layout' | 'theme' | 'text' | 'pagination' | 'at' | 'link' | 'component' | 'include' | 'heading' | 'empty' | 'submit' | 'textField' | 'label' | 'button' | 'variant'
    | 'term' | 'description' | 'example' | 'note' | 'application' | 'activate' | 'bind' | 'to' | 'module' | 'export' | 'rejection' | 'integration' | 'invalid' | 'request' | 'validation' | 'found' | 'optimistic' | 'conflict' | 'domain' | 'counted' | 'cursor' | 'offset' | 'counting' | 'inbound' | 'http' | 'respond' | 'find' | 'when' | 'then' | 'otherwise' | 'default' | 'reject' | 'fail' | 'local' | 'remote' | 'unknown' | 'status' | 'client' | 'base' | 'body' | 'response' | 'errors' | 'path' | 'query' | 'header'
    | 'configuration' | 'using' | 'naming' | 'named' | 'patch' | uiName
    | 'read' | 'modify' | 'load' | 'save'
    | 'where' | 'and' | 'order' | 'asc' | 'desc' | 'is' | 'absent' | 'present' | 'like' | 'contains' | 'starts' | 'ends' | 'with'
    | IDENTIFIER
    | 'value'
    | 'id'
    ;

variableName
    : 'whileTrue' | 'whileFalse' | 'do' | 'let' | 'bean' | 'htmx' | 'vernac' | 'rejects' | 'match' | 'suite' | 'scenario' | 'given' | 'expect' | 'equals' | 'invoke' | 'emitted' | 'count' | 'calls' | 'profile' | 'csrf' | 'action'
    | 'role' | 'authorization' | 'permission' | 'requires' | 'authenticated' | 'all' | 'any'
    | 'tenant' | 'global' | 'tenancy' | 'explicit' | 'unique' | 'references'
    | 'access' | 'mvc' | 'render' | 'fragment' | 'key' | 'redirect' | 'redisplay' | 'model' | 'form' | 'error' | 'view' | 'message' | 'sensitive' | 'page' | 'layout' | 'theme' | 'text' | 'pagination' | 'at' | 'link' | 'component' | 'include' | 'heading' | 'empty' | 'submit' | 'textField' | 'label' | 'button' | 'variant' | 'read' | 'modify'
    | 'term' | 'description' | 'example' | 'note' | 'application' | 'activate' | 'bind' | 'to' | 'module' | 'export' | 'rejection' | 'integration' | 'invalid' | 'request' | 'validation' | 'found' | 'optimistic' | 'conflict' | 'domain' | 'counted' | 'cursor' | 'offset' | 'counting' | 'inbound' | 'http' | 'respond' | 'find' | 'when' | 'then' | 'otherwise' | 'default' | 'reject' | 'fail' | 'local' | 'remote' | 'unknown' | 'status' | 'client' | 'base' | 'body' | 'response' | 'errors' | 'path' | 'query' | 'header'
    | 'configuration' | 'using' | 'naming' | 'named' | 'patch' | uiName
    | 'where' | 'and' | 'order' | 'asc' | 'desc' | 'is' | 'absent' | 'present' | 'like' | 'contains' | 'starts' | 'ends' | 'with'
    | IDENTIFIER
    | 'value'
    | 'id'
    ;

// ==========================================
// Lexer-Tokens
// ==========================================
IDENTIFIER      : IdentifierStart IdentifierPart* ;
fragment IdentifierStart
    : {org.vernac.language.VernacNames.isStart(_input.LA(1))
        || (org.vernac.language.VernacNames.isForbidden(_input.LA(1)) && !Character.isWhitespace(_input.LA(1)))}? .
    ;
fragment IdentifierPart
    : {org.vernac.language.VernacNames.isPart(_input.LA(1))
        || (org.vernac.language.VernacNames.isForbidden(_input.LA(1)) && !Character.isWhitespace(_input.LA(1)))}? .
    ;
STRING_LITERAL  : '"' (~["\\\r\n] | '\\' .)* '"' ;
LONG_LITERAL    : [0-9]+ [lL] ;
INT_LITERAL     : [0-9]+ ;
DECIMAL_LITERAL : [0-9]+ '.' [0-9]+ ;
BOOLEAN_LITERAL : 'true' | 'false' ;

WS            : [ \t\r\n]+ -> skip ;
LINE_COMMENT  : '//' ~[\r\n]* -> channel(HIDDEN) ;
BLOCK_COMMENT : '/*' .*? '*/' -> channel(HIDDEN) ;

ANY_CHAR      : . ;