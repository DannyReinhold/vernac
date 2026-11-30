# Upgrade stored aggregates after tightening an invariant

This example uses the PostgreSQL delivery fixture from the M4 acceptance tests. The first
model allowed the stop title `Legacy`. The replacement model rejects that title while
leaving the SQL schema unchanged. A repository reconstructs the complete graph and
validates it with the current model. Loading by ID, querying and paging therefore all
report the rejection if the selected graph contains that title.

## Audit the existing rows

Run the following read-only query on the fixture database. In a deployed application,
use its generated schema and add the appropriate tenant scope.

```sql
SELECT "@aggregateId", id, title
FROM "querydemo"."Tour.@entity:querydemo.Stop"
WHERE title = 'Legacy'
ORDER BY "@aggregateId", id;
```

Review the affected roots and choose a domain-approved replacement. In this fixture
`Confirmed` is the approved title. Schedule the change with application writes paused
so no concurrent command can persist a stale snapshot during the upgrade.

## Apply the reviewed data migration

```sql
BEGIN;

UPDATE "querydemo"."Tour.@entity:querydemo.Stop"
SET title = 'Confirmed'
WHERE title = 'Legacy';

COMMIT;
```

Run the audit again and verify that it returns no rows. Start the application built
with the tighter rule. Load the repaired root by ID, through a collection query and
through a page. Repeated relationships to a stop still resolve to a single object
per reconstructed root.

For a large deployment, use bounded batches keyed by aggregate ID and entity ID.
Record the last verified key and repeat the audit after the final batch. The fixture
predicate is idempotent, so running the migration again updates only remaining
legacy rows. Run a separate compatibility audit when the rule depends on other
fields or on several children. SQL schema equality alone cannot establish that
historical rows satisfy a revised domain rule.

Repository reconstruction performs no repair and emits no events. The migration
updates stored state explicitly. If the business requires a record of the repair,
include that requirement in the reviewed migration and change procedure.

[Entity and aggregate contract](../contracts/entities-and-aggregates.md) ·
[0.8.0 acceptance scenarios](release-0.8.0-tests.md)
