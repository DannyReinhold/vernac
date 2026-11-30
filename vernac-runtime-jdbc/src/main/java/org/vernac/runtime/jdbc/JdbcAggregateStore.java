// Copyright 2026 Danny Reinhold
// SPDX-License-Identifier: Apache-2.0
package org.vernac.runtime.jdbc;

import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;

import java.sql.*;
import java.time.*;
import java.util.*;
import java.util.function.Function;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.jdbc.core.namedparam.*;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.vernac.runtime.*;
import org.vernac.runtime.pagination.OffsetRequest;
import org.vernac.runtime.pagination.CursorRequest;
import org.vernac.runtime.pagination.PageCursor;
import org.vernac.runtime.pagination.PaginationContractException;
import static org.vernac.runtime.jdbc.JdbcMapping.*;
import static org.vernac.runtime.jdbc.JdbcRows.*;
import org.vernac.runtime.tenancy.*;
import org.vernac.runtime.jdbc.tenancy.JdbcTenantCoordinator;

/** Transaction-scoped complete aggregate persistence using explicit generated bindings. */
@NullMarked
public final class JdbcAggregateStore<A extends AggregateRoot<?>> {
    private final NamedParameterJdbcTemplate jdbc;
    private final Class<A> type;
    private final Domain root;
    private final Map<String,Domain> domains=new LinkedHashMap<>();
    private final Map<String,Table> tables=new LinkedHashMap<>();
    private final List<Table> order;
    private final boolean tenant;
    private final JdbcUniqueConstraints unique;
    private final @Nullable JdbcTenantCoordinator coordinator;

    public JdbcAggregateStore(NamedParameterJdbcTemplate jdbc,Class<A> type,Domain root,List<Domain> entities,List<Table> tables) {
        this(jdbc,type,root,entities,tables,List.of());
    }
    public JdbcAggregateStore(NamedParameterJdbcTemplate jdbc,Class<A> type,Domain root,List<Domain> entities,List<Table> tables,
                              List<UniqueConstraint> constraints) {
        unique = new JdbcUniqueConstraints(jdbc, constraints);
        this.jdbc=Objects.requireNonNull(jdbc); this.type=type; this.root=root;
        domains.put(root.table(),root); entities.forEach(d->domains.put(d.table(),d));
        tables.forEach(t->this.tables.put(t.name(),t));
        order=tables.stream().sorted(Comparator.comparingInt(Table::depth).thenComparing(Table::name)).toList();
        tenant=this.tables.get(root.table()).tenant();
        if(tables.stream().anyMatch(t->t.tenant()!=tenant)) throw new IllegalArgumentException("Mixed tenant storage graph");
        if(tenant) {
            if(domains.values().stream().anyMatch(d->d.ownedRestore()==null)
                    || tables.stream().anyMatch(t->t.columns().stream().noneMatch(c->c.name().equals("@tenantId")&&c.sqlType().equals("UUID"))))
                throw new IllegalArgumentException("Incomplete tenant storage binding");
            var source=jdbc.getJdbcTemplate().getDataSource();
            if(source==null) throw new TenancyException(TenancyException.Code.TENANT_CONTEXT_CONFIGURATION_ERROR);
            coordinator=new JdbcTenantCoordinator(source,order.stream().map(Table::name).toList(),true);
            coordinator.verifyRuntimeRole();
        } else coordinator=null;
    }
    /** Generated adapters publish this capability without exposing their private mappings or JDBC template. */
    public <I> JdbcRepositoryAccess<A,I> extensions(java.util.function.Function<I,UUID> identity, int maximum, String fingerprint) {
        return new JdbcRepositoryAccess<>(this,identity,maximum,fingerprint);
    }
    Object extensionTransaction() {
        requireTransaction();var source=Objects.requireNonNull(jdbc.getJdbcTemplate().getDataSource());
        var holder=TransactionSynchronizationManager.getResource(source);
        if(!(holder instanceof org.springframework.jdbc.datasource.ConnectionHolder connection) || !TransactionSynchronizationManager.isActualTransactionActive() || !TransactionSynchronizationManager.isSynchronizationActive())
            throw new RepositoryExtensionException(RepositoryExtensionException.Code.SCOPE_CHANGED);
        try { if(connection.getConnection().getAutoCommit()) throw new RepositoryExtensionException(RepositoryExtensionException.Code.SCOPE_CHANGED); }
        catch(SQLException unavailable) { throw new RepositoryExtensionException(RepositoryExtensionException.Code.STORAGE_FAILURE); }
        return holder;
    }
    long extensionCount(JdbcRootQuery query) {
        return execute(()->{
            var transaction=extensionTransaction();
            Long count=jdbc.queryForObject("SELECT count(*) FROM "+root.table()+" WHERE "+scopedWhere(query.condition()),bindParameters(query.parameters()),Long.class);
            if(extensionTransaction()!=transaction || count==null || count<0) throw new RepositoryExtensionException(RepositoryExtensionException.Code.INVALID_RESULT);
            return count;
        });
    }
    Object extensionSnapshot(A aggregate) {
        if(!type.isInstance(aggregate) || aggregate.persistenceState().version()<1) throw new RepositoryExtensionException(RepositoryExtensionException.Code.INVALID_RESULT);
        var graph=new ReadBoundary(root.id().apply(aggregate)); graph.entity(root.table(),aggregate);
        return graph.rows;
    }
    /** Encoding is used only to compare read images. It never adopts NEW/DETACHED ownership or writes SQL. */
    private final class ReadBoundary implements Writer {
        final UUID aggregateId;
        final Map<String,List<Map<String,@Nullable Object>>> rows=new LinkedHashMap<>();
        final Map<Identity,Object> instances=new LinkedHashMap<>();
        final Set<Identity> active=new HashSet<>();long rowNumber;
        ReadBoundary(UUID aggregateId){this.aggregateId=aggregateId;}
        public Map<String,@Nullable Object> row(String table) {
            var binding=tables.get(table);if(binding==null)throw new RepositoryExtensionException(RepositoryExtensionException.Code.INVALID_RESULT);
            Map<String,@Nullable Object> row=new LinkedHashMap<>();for(var column:binding.columns())row.put(column.name(),null);
            if(tenant)row.put("@tenantId",TenantContext.requireTenant().value());
            if(row.containsKey("@aggregateId"))row.put("@aggregateId",aggregateId);
            if(row.containsKey("@rowId"))row.put("@rowId",new UUID(0,++rowNumber));
            rows.computeIfAbsent(table,key->new ArrayList<>()).add(row);return row;
        }
        public UUID entity(String table,Object value) {
            TenantOwnership ownership=value instanceof AggregateRoot<?> aggregate?aggregate.persistenceState().ownership():value instanceof Entity<?> entity?entity.__vernacTenantOwnership():null;
            if(ownership==null || tenant && (ownership.origin()!=TenantOwnership.Origin.RESTORED || !ownership.tenant().filter(TenantContext.requireTenant()::equals).isPresent()) || !tenant && !ownership.isUnscoped())
                throw new RepositoryExtensionException(RepositoryExtensionException.Code.INVALID_RESULT);
            var domain=domains.get(table);if(domain==null)throw new RepositoryExtensionException(RepositoryExtensionException.Code.INVALID_RESULT);
            UUID id=domain.id().apply(value);var key=new Identity(table,id);
            if(active.contains(key))throw new RepositoryExtensionException(RepositoryExtensionException.Code.INVALID_RESULT);
            var previous=instances.putIfAbsent(key,value);if(previous!=null){if(previous!=value)throw new RepositoryExtensionException(RepositoryExtensionException.Code.INVALID_RESULT);return id;}
            active.add(key);var row=row(table);row.put("id",id);for(Field field:domain.fields())field.value().write(field.getter().apply(value),row,this,true);active.remove(key);return id;
        }
    }
    public A byId(UUID id) { return execute(()->byIdImpl(id)); }
    private A byIdImpl(UUID id) {
        requireTransaction(); Objects.requireNonNull(id);
        var rows=readRows(id);
        var roots=rows.get(root.table());
        if(roots.isEmpty()) throw new AggregateNotFoundException(type,id);
        long version=((Number)roots.getFirst().get("@version")).longValue();
        var current=jdbc.query("SELECT "+q("@version")+" FROM "+root.table()+" WHERE "+scopedWhere(q("id")+"=:id"),bindParameters(Map.of("id",id)),(rs,n)->rs.getLong(1));
        if(current.size()!=1 || current.getFirst()!=version) throw conflict(id);
        return type.cast(new ReadGraph(rows).entity(root.table(),id));
    }
    /** Loads roots selected in one statement, then batches each relation and checks root versions. */
    public List<A> find(String where, String ordering, SqlParameterSource parameters, boolean singleton, String queryName) {
        return execute(()->findImpl(where,ordering,parameters,singleton,queryName));
    }
    private List<A> findImpl(String where, String ordering, SqlParameterSource parameters, boolean singleton, String queryName) {
        requireTransaction();
        Table rootTable=tables.get(root.table());
        String sql="SELECT "+String.join(", ",rootTable.columns().stream().map(c->q(c.name())).toList())
                +" FROM "+root.table()+" WHERE "+scopedWhere(where)
                +(ordering.isEmpty()?"":" ORDER BY "+ordering)+(singleton?" LIMIT 2":"");
        var roots=jdbc.query(sql,bindParameters(parameters),(rs,n)->readRow(rootTable,rs));
        if(singleton && roots.size()>1) throw new NonUniqueQueryResultException(queryName);
        return restoreRoots(roots);
    }
    private List<A> restoreRoots(List<Map<String,@Nullable Object>> roots) {
        if(roots.isEmpty()) return List.of();
        var ids=roots.stream().map(r->(UUID)r.get("id")).toList();
        Map<UUID,Map<String,List<Map<String,@Nullable Object>>>> graphs=new LinkedHashMap<>();
        for(var row:roots) {
            var graph=new LinkedHashMap<String,List<Map<String,@Nullable Object>>>();
            for(var table:order) graph.put(table.name(),new ArrayList<>());
            graph.get(root.table()).add(row);
            graphs.put((UUID)row.get("id"),graph);
        }
        // Bound IN lists in chunks; no per-root or per-entity query loop.
        for(int offset=0;offset<ids.size();offset+=1000) {
            var batch=ids.subList(offset,Math.min(offset+1000,ids.size()));
            readRelations(batch, graphs);
            verifyRootVersions(batch, graphs);
        }
        List<A> result=new ArrayList<>();
        for(UUID id:ids) result.add(type.cast(new ReadGraph(graphs.get(id)).entity(root.table(),id)));
        return List.copyOf(result);
    }
    private void readRelations(List<UUID> batch,
            Map<UUID,Map<String,List<Map<String,@Nullable Object>>>> graphs) {
        for (Table table : order) {
            if (table.name().equals(root.table())) continue;
            String owner = table.columns().stream().anyMatch(c -> c.name().equals("@aggregateId"))
                    ? "@aggregateId" : "@ownerId";
            String columns = String.join(", ", table.columns().stream().map(c -> q(c.name())).toList());
            String sql = "SELECT " + columns + " FROM " + table.name()
                    + " WHERE " + scopedWhere(q(owner) + " IN (:ids)");
            var rows = jdbc.query(sql, bindParameters(Map.of("ids", batch)), (rs, n) -> readRow(table, rs));
            for (var row : rows) graphs.get((UUID) row.get(owner)).get(table.name()).add(row);
        }
    }

    private void verifyRootVersions(List<UUID> batch,
            Map<UUID,Map<String,List<Map<String,@Nullable Object>>>> graphs) {
        String sql = "SELECT " + q("id") + ", " + q("@version") + " FROM " + root.table()
                + " WHERE " + scopedWhere(q("id") + " IN (:ids)");
        var versions = jdbc.query(sql, bindParameters(Map.of("ids", batch)),
                (rs, n) -> Map.entry(rs.getObject(1, UUID.class), rs.getLong(2)));
        Map<UUID,Long> current = new HashMap<>();
        versions.forEach(e -> current.put(e.getKey(), e.getValue()));
        for (UUID id : batch) {
            long expected = ((Number) graphs.get(id).get(root.table()).getFirst().get("@version")).longValue();
            if (!Objects.equals(current.get(id), expected)) throw conflict(id);
        }
    }

    /** Materialized root window; the count and selected roots share one PostgreSQL statement snapshot. */
    public record OffsetWindow<A>(List<A> items, boolean hasNext, long totalElements) { }

    public OffsetWindow<A> offset(String where, String ordering, SqlParameterSource parameters,
            OffsetRequest request, boolean counting, int maximumPageSize) {
        return execute(() -> {
            var table = tables.get(root.table());
            var window = offsetImpl(where, ordering, parameters, request, counting, maximumPageSize, List.of(),
                    (rs, index) -> readRow(table, rs));
            return new OffsetWindow<>(restoreRoots(window.items()), window.hasNext(), window.totalElements());
        });
    }

    public record ReportColumn(String expression, String sqlType) {}

    public <R> OffsetWindow<R> reportOffset(String where, String ordering, SqlParameterSource parameters,
            OffsetRequest request, boolean counting, int maximumPageSize, List<ReportColumn> columns,
            Function<Object[], R> factory) {
        return execute(() -> {
            return offsetImpl(where, ordering, parameters, request, counting, maximumPageSize,
                    reportColumns(columns), reportMapper(columns, factory));
        });
    }

    private static List<String> reportColumns(List<ReportColumn> columns) {
        var projection = new ArrayList<String>();
        for (int i = 0; i < columns.size(); i++)
            projection.add(columns.get(i).expression() + " AS " + q("@report:" + i));
        return projection;
    }

    private static <R> org.springframework.jdbc.core.RowMapper<R> reportMapper(
            List<ReportColumn> columns, Function<Object[], R> factory) {
        return (rs, index) -> {
            var values = new Object[columns.size()];
            for (int i = 0; i < columns.size(); i++)
                values[i] = readColumn(rs, "@report:" + i, columns.get(i).sqlType());
            return factory.apply(values);
        };
    }

    private <R> OffsetWindow<R> offsetImpl(String where, String ordering, SqlParameterSource parameters,
            OffsetRequest request, boolean counting, int maximumPageSize, List<String> projection,
            org.springframework.jdbc.core.RowMapper<R> mapper) {
        requireTransaction();
        Objects.requireNonNull(request).size().checkMaximum(maximumPageSize);
        if(ordering.isBlank()) throw new IllegalArgumentException("Pagination requires explicit ordering");
        Table rootTable=tables.get(root.table());
        var bound=bindParameters(parameters);
        bound.addValue("__vernacLimit", counting?(long)request.pageSize():(long)request.pageSize()+1)
                .addValue("__vernacOffset",request.offset());
        String columns=String.join(", ",rootTable.columns().stream().map(c->q(c.name())).toList());
        String filtered="SELECT "+columns+(projection.isEmpty() ? "" : ", " + String.join(", ", projection))
                +" FROM "+root.table()+" WHERE "+scopedWhere(where);
        String sql;
        if(counting) {
            // A left join retains the count even for an empty/out-of-range page. Internal aliases cannot collide with domain columns.
            sql="WITH "+q("@matches")+" AS MATERIALIZED ("+filtered+"), "
                    +q("@page")+" AS (SELECT *, row_number() OVER (ORDER BY "+ordering+") AS "+q("@pageOrdinal")
                    +" FROM "+q("@matches")+" ORDER BY "+ordering+" LIMIT :__vernacLimit OFFSET :__vernacOffset) "
                    +"SELECT "+q("@page")+".*, "+q("@count")+"."+q("@totalElements")
                    +" FROM (SELECT count(*) AS "+q("@totalElements")+" FROM "+q("@matches")+") "+q("@count")
                    +" LEFT JOIN "+q("@page")+" ON TRUE ORDER BY "+q("@page")+"."+q("@pageOrdinal");
        } else sql=filtered+" ORDER BY "+ordering+" LIMIT :__vernacLimit OFFSET :__vernacOffset";
        long[] total={0};
        var rows=jdbc.query(sql,bound,(rs,n)->{
            if(counting) total[0]=rs.getLong("@totalElements");
            return rs.getObject("id") == null || n >= request.pageSize() ? null : mapper.mapRow(rs, n);
        });
        var roots=rows.stream().filter(Objects::nonNull).limit(request.pageSize()).toList();
        boolean hasNext=counting ? request.offset()<total[0] && total[0]-request.offset()>request.pageSize()
                : rows.size()>request.pageSize();
        return new OffsetWindow<>(roots,hasNext,total[0]);
    }

    public record CursorWindow<A>(List<A> items, Optional<PageCursor> nextCursor) { }

    /** Exclusive lexicographic boundary over exactly the physical keys used by ORDER BY. */
    public CursorWindow<A> cursor(String queryName, String modelFingerprint, String where,
            List<JdbcCursorSort> sorting, SqlParameterSource parameters, CursorRequest request,
            int maximumPageSize, JdbcCursorCodec codec) {
        return execute(() -> {
            var table = tables.get(root.table());
            var window = cursorImpl(queryName, modelFingerprint, where, sorting, parameters, request,
                    maximumPageSize, codec, List.of(), (rs, index) -> readRow(table, rs));
            return new CursorWindow<>(restoreRoots(window.items()), window.nextCursor());
        });
    }

    public <R> CursorWindow<R> reportCursor(String queryName, String modelFingerprint, String where,
            List<JdbcCursorSort> sorting, SqlParameterSource parameters, CursorRequest request,
            int maximumPageSize, JdbcCursorCodec codec, List<ReportColumn> columns, Function<Object[], R> factory) {
        return execute(() -> cursorImpl(queryName, modelFingerprint, where, sorting, parameters, request,
                maximumPageSize, codec, reportColumns(columns), reportMapper(columns, factory)));
    }

    private record CursorRow<R>(R item, List<Object> keys) {}

    private <R> CursorWindow<R> cursorImpl(String queryName, String modelFingerprint, String where,
            List<JdbcCursorSort> sorting, SqlParameterSource parameters, CursorRequest request,
            int maximumPageSize, JdbcCursorCodec codec, List<String> reportProjection,
            org.springframework.jdbc.core.RowMapper<R> mapper) {
        requireTransaction(); Objects.requireNonNull(request).size().checkMaximum(maximumPageSize);
        if(sorting.isEmpty()) throw new PaginationContractException("Cursor pagination requires explicit sorting");
        Table rootTable=tables.get(root.table());
        List<String> keys = new ArrayList<>(), expressions = new ArrayList<>(), keyTypes = new ArrayList<>();
        List<Boolean> descending = new ArrayList<>(), strings = new ArrayList<>();
        Map<String, JdbcCursorSort.ProjectedKey> projected = new LinkedHashMap<>();
        for (var sort : sorting) {
            var columns = sort.orderedColumns();
            for (int i = 0; i < columns.size(); i++) {
                String column = columns.get(i);
                if (sort.projected().isEmpty()) {
                    var stored = rootTable.columns().stream().filter(c -> c.name().equals(column)).findFirst()
                            .orElseThrow(() -> new PaginationContractException("Unknown cursor storage key"));
                    keyTypes.add(stored.sqlType());
                    keys.add(column);
                    expressions.add(q(column));
                } else {
                    String alias = "@cursorKey:" + keys.size();
                    var key = sort.projected().get(i);
                    projected.put(alias, key);
                    keyTypes.add(key.sqlType());
                    keys.add(alias);
                    expressions.add(key.expression());
                }
                descending.add(sort.descending());
                strings.add(sort.scalar().equals("String"));
            }
        }
        if(!keys.getLast().equals("id")) throw new PaginationContractException("Cursor ordering must end in root id");
        var bound=bindParameters(parameters);
        byte[] context=JdbcCursorCodec.context(queryName,modelFingerprint,root.table(),where,sorting,bound);
        String boundary="";
        if(request.cursor().isPresent()) {
            var values=codec.open(request.cursor().get(),context,keys.size());
            List<String> prefixes=new ArrayList<>(),alternatives=new ArrayList<>();
            for(int i=0;i<keys.size();i++) {
                String name="__vernacBoundary"+i;
                bound.addValue(name,values.get(i));
                String left=expressions.get(i)+(strings.get(i)?" COLLATE \"C\"":"");
                String right=strings.get(i)?"CAST(:"+name+" AS text) COLLATE \"C\"":":"+name;
                String comparison=left+(descending.get(i)?" < ":" > ")+right;
                alternatives.add("("+(prefixes.isEmpty()?"":String.join(" AND ",prefixes)+" AND ")+comparison+")");
                // BigDecimal deliberately uses numeric-prefix equality: its scale is not an ORDER BY component.
                prefixes.add(left+" = "+right);
            }
            boundary="("+String.join(" OR ",alternatives)+")";
        }
        String condition=where.isEmpty()?boundary:boundary.isEmpty()?where:"("+where+") AND "+boundary;
        var columns = reportProjection.isEmpty()
                ? new ArrayList<>(rootTable.columns().stream().map(c -> q(c.name())).toList())
                : new ArrayList<>(new LinkedHashSet<>(keys.stream().filter(key -> !projected.containsKey(key)).map(JdbcRows::q).toList()));
        columns.addAll(reportProjection);
        projected.forEach((alias, key) -> columns.add(key.expression() + " AS " + q(alias)));
        String ordering = String.join(", ", sorting.stream().map(JdbcCursorSort::sql).toList());
        bound.addValue("__vernacLimit", (long) request.pageSize() + 1);
        var rows = jdbc.query("SELECT " + String.join(", ", columns) + " FROM " + root.table()
                + " WHERE " + scopedWhere(condition) + " ORDER BY " + ordering + " LIMIT :__vernacLimit",
                bound, (rs, n) -> {
                    if (n >= request.pageSize()) return null;
                    var values = new ArrayList<Object>();
                    if (n == request.pageSize() - 1)
                        for (int i = 0; i < keys.size(); i++)
                            values.add(Objects.requireNonNull(readColumn(rs, keys.get(i), keyTypes.get(i)),
                                    "Required cursor key is absent"));
                    return new CursorRow<>(Objects.requireNonNull(mapper.mapRow(rs, n)), values);
                });
        var page = rows.stream().filter(Objects::nonNull).toList();
        var next = rows.size() > request.pageSize()
                ? Optional.of(codec.seal(context, page.getLast().keys())) : Optional.<PageCursor>empty();
        return new CursorWindow<>(page.stream().map(CursorRow::item).toList(), next);
    }
    public A save(A aggregate) {
        org.vernac.runtime.BehaviorModification.requireOutsideCandidate();
        return execute(() -> saveImpl(aggregate));
    }
    private A saveImpl(A aggregate) {
        requireTransaction(); unique.requireWriter(); Objects.requireNonNull(aggregate);
        UUID id=root.id().apply(aggregate);
        long version=aggregate.persistenceState().version();
        if(tenant && version==0 && aggregate.persistenceState().ownership().origin()!=TenantOwnership.Origin.NEW)
            throw new TenancyException(TenancyException.Code.TENANT_OWNERSHIP_MISMATCH);
        if(version==Long.MAX_VALUE) throw new IllegalStateException("Persistence version exhausted");
        WriteGraph graph=new WriteGraph(id);
        graph.entity(root.table(),aggregate); // Detect conflicting instances before the first SQL write.
        Map<String,@Nullable Object> row=graph.rows.get(root.table()).getFirst();
        row.put("@version",version+1);
        Table rootTable=tables.get(root.table());
        if(version==0) insert(rootTable,row);
        else if(update(rootTable,row," AND "+q("@version")+"=:expectedVersion",version)!=1) throw conflict(id);
        // The root write holds the optimistic-lock row lock until transaction completion.
        var stored=version==0 ? new HashMap<String,List<Map<String,@Nullable Object>>>() : readRows(id);
        deleteObsoleteRelations(graph, stored);
        writeDesiredRelations(graph, stored);
        aggregate.persistenceState().version(version+1);
        return aggregate;
    }
    private void deleteObsoleteRelations(WriteGraph graph,
            Map<String,List<Map<String,@Nullable Object>>> stored) {
        for(Table t:order.reversed()) {
            if(t.name().equals(root.table())) continue;
            var desired=index(t,graph.rows.getOrDefault(t.name(),List.of()));
            for(var old:stored.getOrDefault(t.name(),List.of())) {
                var next=desired.get(key(t,old));
                if(next==null || replacedValueRow(old,next)) deleteRow(t,old);
            }
        }
    }

    private void writeDesiredRelations(WriteGraph graph,
            Map<String,List<Map<String,@Nullable Object>>> stored) {
        for(Table t:order) {
            if(t.name().equals(root.table())) continue;
            var existing=index(t,stored.getOrDefault(t.name(),List.of()));
            for(var next:graph.rows.getOrDefault(t.name(),List.of())) {
                var old=existing.get(key(t,next));
                if(old==null || replacedValueRow(old,next)) insert(t,next);
                else if(!old.equals(next)) update(t,next,"",0);
            }
        }
    }

    public void delete(A aggregate) {
        org.vernac.runtime.BehaviorModification.requireOutsideCandidate();
        execute(() -> { deleteImpl(aggregate); return true; });
    }
    private void deleteImpl(A aggregate) {
        requireTransaction(); unique.requireWriter(); checkOwnership(aggregate); UUID id=root.id().apply(aggregate);
        long version=aggregate.persistenceState().version();
        if(version==0) throw conflict(id);
        int locked=jdbc.update("UPDATE "+root.table()+" SET "+q("@version")+"="+q("@version")
                +" WHERE "+scopedWhere(q("id")+"=:id AND "+q("@version")+"=:version"),bindParameters(Map.of("id",id,"version",version)));
        if(locked!=1) throw conflict(id);
        var stored=readRows(id);
        for(Table table:order.reversed()) for(var row:stored.get(table.name())) deleteRow(table,row);
    }
    private Map<String,List<Map<String,@Nullable Object>>> readRows(UUID id) {
        Map<String,List<Map<String,@Nullable Object>>> rows=new LinkedHashMap<>();
        for(Table table:order) rows.put(table.name(),jdbc.query("SELECT "+String.join(", ",table.columns().stream().map(c->q(c.name())).toList())
                +" FROM "+table.name()+" WHERE "+scopedWhere(table.predicate()),bindParameters(Map.of("aggregateId",id)),(rs,n)->readRow(table,rs)));
        return rows;
    }
    private static boolean replacedValueRow(Map<String,@Nullable Object> old,Map<String,@Nullable Object> next) {
        return old.containsKey("@rowId") && !Objects.equals(old.get("@rowId"),next.get("@rowId"));
    }
    private void insert(Table t,Map<String,@Nullable Object> row) {
        jdbc.update("INSERT INTO "+t.name()+" ("+String.join(", ",t.columns().stream().map(c->q(c.name())).toList())+") VALUES ("
                +String.join(", ",java.util.stream.IntStream.range(0,t.columns().size()).mapToObj(i->":p"+i).toList())+")",params(t,row));
    }
    private int update(Table t,Map<String,@Nullable Object> row,String suffix,long version) {
        List<String> assignments=new ArrayList<>();
        for(int i=0;i<t.columns().size();i++) if(!t.key().contains(t.columns().get(i).name()) && !t.columns().get(i).name().equals("@tenantId")) assignments.add(q(t.columns().get(i).name())+"=:p"+i);
        if(assignments.isEmpty()) return 1;
        return jdbc.update("UPDATE "+t.name()+" SET "+String.join(", ",assignments)+" WHERE "+where(t)+suffix,
                params(t,row).addValue("expectedVersion",version));
    }
    private void deleteRow(Table t,Map<String,@Nullable Object> row) { jdbc.update("DELETE FROM "+t.name()+" WHERE "+where(t),params(t,row)); }
    private static String where(Table t) {
        List<String> clauses=new ArrayList<>();
        for(int i=0;i<t.columns().size();i++) if(t.key().contains(t.columns().get(i).name()) || t.tenant() && t.columns().get(i).name().equals("@tenantId")) clauses.add(q(t.columns().get(i).name())+"=:p"+i);
        return String.join(" AND ",clauses);
    }
    private static Map<List<Object>,Map<String,@Nullable Object>> index(Table table,List<Map<String,@Nullable Object>> rows) {
        Map<List<Object>,Map<String,@Nullable Object>> result=new HashMap<>();
        for(var row:rows) if(result.put(key(table,row),row)!=null) throw malformed("Duplicate row key: "+table.name());
        return result;
    }
    private static List<Object> key(Table t,Map<String,@Nullable Object> row) { return t.key().stream().map(row::get).toList(); }
    private <T> T execute(java.util.function.Supplier<T> action) {
        try {return action.get();}
        catch(org.springframework.dao.DataAccessException failure) {
            unique.rethrowRecognized(failure);
            if(!tenant) throw failure;
            if(failure instanceof org.springframework.dao.DuplicateKeyException
                    || failure instanceof OptimisticLockingFailureException)
                throw new OptimisticLockingFailureException("Tenant aggregate persistence conflict");
            // PostgreSQL DETAIL and driver causes may contain tenant IDs or business values.
            throw new TenancyException(TenancyException.Code.TENANT_STORAGE_FAILURE);
        }
    }
    private String scopedWhere(String where) {
        // TRUE keeps the shared SQL assembly valid for an empty unscoped predicate.
        return tenant ? q("@tenantId")+"=:__vernacTenant"+(where.isBlank()?"":" AND ("+where+")")
                : where.isBlank()?"TRUE":where;
    }
    private MapSqlParameterSource bindParameters(Map<String,?> values) { return bindParameters(new MapSqlParameterSource(values)); }
    private MapSqlParameterSource bindParameters(SqlParameterSource values) {
        var result=new MapSqlParameterSource();
        for(String name:Objects.requireNonNull(values.getParameterNames(),"Query parameter names required")) {
            if(tenant && name.equals("__vernacTenant")) throw new TenancyException(TenancyException.Code.TENANT_CONTEXT_CONFIGURATION_ERROR);
            result.addValue(name,values.getValue(name),values.getSqlType(name),values.getTypeName(name));
        }
        if(tenant) result.addValue("__vernacTenant",TenantContext.requireTenant().value());
        return result;
    }
    private void checkOwnership(Object value) {
        TenantOwnership ownership=value instanceof AggregateRoot<?> aggregate ? aggregate.persistenceState().ownership()
                :value instanceof Entity<?> entity ? entity.__vernacTenantOwnership():null;
        if(ownership==null) throw new TenancyException(TenancyException.Code.TENANT_OWNERSHIP_MISMATCH);
        if(tenant) ownership.claimForTenant(TenantContext.requireTenant()); else ownership.claimUnscoped();
    }
    private void requireTransaction() {
        unique.requireBound();
        if(coordinator!=null) {coordinator.requireBound();return;}
        if(!TransactionSynchronizationManager.isActualTransactionActive()) throw new IllegalTransactionStateException("Vernac repositories require an active usecase transaction");
    }
    private OptimisticLockingFailureException conflict(UUID id) { return new OptimisticLockingFailureException("Aggregate changed or was removed: "+type.getName()+" / "+id); }
    private record Identity(String table,UUID id) { }

    private final class WriteGraph implements Writer {
        final UUID aggregateId;
        final Map<String,List<Map<String,@Nullable Object>>> rows=new LinkedHashMap<>();
        final Map<Identity,Object> instances=new HashMap<>();
        final Set<Identity> active=new HashSet<>();
        WriteGraph(UUID aggregateId) { this.aggregateId=aggregateId; }
        public Map<String,@Nullable Object> row(String table) {
            Map<String,@Nullable Object> row=new LinkedHashMap<>();
            for(var column:tables.get(table).columns()) row.put(column.name(),null);
            if(tenant) row.put("@tenantId",TenantContext.requireTenant().value());
            if(row.containsKey("@aggregateId")) row.put("@aggregateId",aggregateId);
            if(row.containsKey("@rowId")) row.put("@rowId",UUID.randomUUID());
            rows.computeIfAbsent(table,k->new ArrayList<>()).add(row);
            return row;
        }
        public UUID entity(String table,Object value) {
            checkOwnership(value);
            Domain domain=domains.get(table); UUID id=domain.id().apply(value); Identity key=new Identity(table,id);
            if(active.contains(key)) throw new IllegalArgumentException("Cyclic entity graph: "+key);
            Object previous=instances.putIfAbsent(key,value);
            if(previous!=null) {
                if(previous!=value) throw new IllegalArgumentException("Different entity instances share one identity: "+key);
                return id;
            }
            active.add(key);
            Map<String,@Nullable Object> row=row(table); row.put("id",id);
            for(Field f:domain.fields()) f.value().write(f.getter().apply(value),row,this,true);
            active.remove(key);
            return id;
        }
    }
    private final class ReadGraph implements Reader {
        final Map<String,List<Map<String,@Nullable Object>>> rows;
        final Map<Identity,Object> instances=new HashMap<>();
        final Set<Identity> active=new HashSet<>();
        final Map<String,Map<UUID,Map<String,@Nullable Object>>> states=new HashMap<>();
        ReadGraph(Map<String,List<Map<String,@Nullable Object>>> rows) {
            this.rows=rows;
            for(String table:domains.keySet()) {
                Map<UUID,Map<String,@Nullable Object>> indexed=new HashMap<>();
                for(var row:rows.get(table)) indexed.put((UUID)row.get("id"),row);
                states.put(table,indexed);
            }
        }
        public List<Map<String,@Nullable Object>> rows(String table) { return rows.get(table); }
        public Object entity(String table,UUID id) {
            Identity key=new Identity(table,id);
            if(instances.containsKey(key)) return instances.get(key);
            if(!active.add(key)) throw malformed("Cyclic stored entity graph: "+key);
            var row=states.get(table).get(id);
            if(row==null) throw malformed("Missing entity state: "+key);
            var d=domains.get(table);
            Object[] fields=d.fields().stream().map(f->f.value().read(row,this)).toArray();
            Object value=d.ownedRestore()==null ? d.restore().apply(id,fields)
                    : d.ownedRestore().restore(id,fields,tenant?TenantOwnership.restored(TenantId.of((UUID)row.get("@tenantId"))):TenantOwnership.unscoped());
            active.remove(key); instances.put(key,value); return value;
        }
    }
}
