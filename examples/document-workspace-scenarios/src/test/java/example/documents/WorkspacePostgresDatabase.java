package example.documents;
import java.util.UUID;

/** An isolated workspace database with a non-owner, RLS-bound runtime login. */
final class WorkspacePostgresDatabase {
    private WorkspacePostgresDatabase() {}

    @FunctionalInterface
    interface DatabaseTest {
        void run(javax.sql.DataSource database) throws Exception;
    }

    static void run(java.util.List<String> resources, java.util.List<String> schemas, DatabaseTest test) throws Exception {
        var admin = new org.postgresql.ds.PGSimpleDataSource();
        admin.setUrl(java.util.Objects.requireNonNull(System.getenv("VERNAC_PG_TEST_URL"),
                "Set VERNAC_PG_TEST_URL for the disposable workspace tests"));
        admin.setUser(System.getenv("VERNAC_PG_TEST_USER"));
        admin.setPassword(System.getenv("VERNAC_PG_TEST_PASSWORD"));
        String suffix = UUID.randomUUID().toString().replace("-", "");
        String database = "workspace_" + suffix;
        String role = "workspace_role_" + suffix;
        String password = UUID.randomUUID().toString();
        try (var connection = admin.getConnection(); var sql = connection.createStatement()) {
            sql.execute("CREATE ROLE " + role + " LOGIN NOSUPERUSER NOBYPASSRLS PASSWORD '" + password + "'");
            try {
                sql.execute("CREATE DATABASE " + database);
                try {
                    var owner = new org.postgresql.ds.PGSimpleDataSource();
                    owner.setUrl(admin.getUrl());
                    owner.setDatabaseName(database);
                    owner.setUser(admin.getUser());
                    owner.setPassword(admin.getPassword());
                    try (var target = owner.getConnection(); var ddl = target.createStatement()) {
                        for (String resource : resources) {
                            try (var schema = WorkspacePostgresDatabase.class.getResourceAsStream(resource)) {
                                ddl.execute(new String(java.util.Objects.requireNonNull(schema, resource).readAllBytes(),
                                        java.nio.charset.StandardCharsets.UTF_8));
                            }
                        }
                        for (String schemaName : schemas) {
                            String quoted = "\"" + schemaName.replace("\"", "\"\"") + "\"";
                            ddl.execute("GRANT USAGE ON SCHEMA " + quoted + " TO " + role);
                            ddl.execute("GRANT SELECT, INSERT, UPDATE, DELETE ON ALL TABLES IN SCHEMA " + quoted + " TO " + role);
                        }
                    }
                    var runtime = new org.postgresql.ds.PGSimpleDataSource();
                    runtime.setUrl(owner.getUrl());
                    runtime.setUser(role);
                    runtime.setPassword(password);
                    test.run(runtime);
                } finally {
                    sql.execute("DROP DATABASE " + database + " WITH (FORCE)");
                }
            } finally {
                sql.execute("DROP ROLE " + role);
            }
        }
    }

}
