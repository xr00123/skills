import java.io.IOException;
import java.io.InputStream;
import java.math.BigDecimal;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.Driver;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Types;
import java.time.temporal.TemporalAccessor;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Properties;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

public class DmReadonly {
    private static final int DEFAULT_LIMIT = 20;
    private static final int MAX_LIMIT = 100;
    private static final int QUERY_TIMEOUT_SECONDS = 15;
    private static final Pattern IDENTIFIER = Pattern.compile("[A-Za-z_][A-Za-z0-9_$#]*");
    private static final Pattern PLACEHOLDER = Pattern.compile("\\$\\{([^}:]+)(?::([^}]*))?}");
    private static final Set<String> SKIP_DIRS = Set.of(".git", ".idea", ".gradle", "node_modules", "target", "build", "dist");

    private static final List<String> URL_KEYS = List.of(
            "jdbc.url", "jdbcUrl", "db.url", "datasource.url", "spring.datasource.url", "url");
    private static final List<String> USER_KEYS = List.of(
            "jdbc.username", "db.username", "datasource.username", "spring.datasource.username", "username", "user");
    private static final List<String> PASSWORD_KEYS = List.of(
            "jdbc.password", "db.password", "datasource.password", "spring.datasource.password", "password");
    private static final List<String> DRIVER_KEYS = List.of(
            "jdbc.driver", "jdbc.driverClassName", "driverClassName", "driver-class-name",
            "spring.datasource.driver-class-name", "driver");
    private static final List<String> DRIVER_JAR_KEYS = List.of(
            "jdbc.driverJar", "jdbc.driverLocation", "driverJar", "driver.jar", "dm.jdbc.jar");

    public static void main(String[] rawArgs) {
        Config config = null;
        try {
            Arguments args = Arguments.parse(rawArgs);
            if (args.command == null || args.has("help")) {
                printJson(success(Map.of(
                        "tool", "dm-readonly",
                        "commands", List.of("check", "list-tables", "describe", "read"),
                        "maxLimit", MAX_LIMIT)));
                return;
            }
            if (!Set.of("check", "list-tables", "describe", "read").contains(args.command)) {
                throw new ToolException("UNSUPPORTED_OPERATION", "仅支持 check、list-tables、describe 和 read");
            }

            ConfigResult result = Config.load(args);
            if (result.response != null) {
                printJson(result.response);
                System.exit(2);
                return;
            }
            config = result.config;
            try (Connection connection = config.connect()) {
                enableReadOnly(connection);
                Map<String, Object> response = switch (args.command) {
                    case "check" -> check(connection, config);
                    case "list-tables" -> listTables(connection, args, config);
                    case "describe" -> describe(connection, args, config);
                    case "read" -> readRows(connection, args, config);
                    default -> throw new ToolException("UNSUPPORTED_OPERATION", "不支持的操作");
                };
                printJson(response);
            }
        } catch (ToolException e) {
            printJson(error(e.code, sanitize(e.getMessage(), config)));
            System.exit(1);
        } catch (Throwable e) {
            printJson(error("UNEXPECTED_ERROR", sanitize(rootMessage(e), config)));
            System.exit(1);
        }
    }

    private static void enableReadOnly(Connection connection) throws SQLException {
        connection.setReadOnly(true);
        connection.setAutoCommit(false);
    }

    private static Map<String, Object> check(Connection connection, Config config) throws SQLException {
        DatabaseMetaData meta = connection.getMetaData();
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("operation", "check");
        data.put("databaseProduct", meta.getDatabaseProductName());
        data.put("databaseVersion", meta.getDatabaseProductVersion());
        data.put("driverName", meta.getDriverName());
        data.put("driverVersion", meta.getDriverVersion());
        data.put("readOnly", connection.isReadOnly());
        data.put("configFile", config.configPath == null ? null : config.configPath.toString());
        return success(data);
    }

    private static Map<String, Object> listTables(Connection connection, Arguments args, Config config) throws SQLException {
        int limit = args.limit();
        String schema = defaultSchema(connection, args.value("schema"), config.username);
        List<Map<String, Object>> tables = new ArrayList<>();
        DatabaseMetaData meta = connection.getMetaData();
        try (ResultSet rs = meta.getTables(null, schema, "%", new String[]{"TABLE", "VIEW"})) {
            while (rs.next() && tables.size() < limit) {
                Map<String, Object> table = new LinkedHashMap<>();
                table.put("schema", rs.getString("TABLE_SCHEM"));
                table.put("name", rs.getString("TABLE_NAME"));
                table.put("type", rs.getString("TABLE_TYPE"));
                table.put("remarks", rs.getString("REMARKS"));
                tables.add(table);
            }
        }
        tables.sort(Comparator.comparing(v -> String.valueOf(v.get("name"))));
        return success(Map.of(
                "operation", "list-tables",
                "schema", schema,
                "tables", tables,
                "returnedRows", tables.size(),
                "limit", limit));
    }

    private static Map<String, Object> describe(Connection connection, Arguments args, Config config) throws SQLException {
        String table = requiredIdentifier(args, "table");
        String schema = checkedOptionalIdentifier(defaultSchema(connection, args.value("schema"), config.username), "schema");
        TableInfo info = loadTableInfo(connection, schema, table);
        if (info.columns.isEmpty()) {
            throw new ToolException("TABLE_NOT_FOUND", "找不到指定表或当前账号没有读取权限");
        }
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("operation", "describe");
        data.put("schema", schema);
        data.put("table", table);
        data.put("columns", info.columns);
        data.put("primaryKeys", info.primaryKeys);
        return success(data);
    }

    private static Map<String, Object> readRows(Connection connection, Arguments args, Config config) throws SQLException {
        int limit = args.limit();
        String table = requiredIdentifier(args, "table");
        String schema = checkedOptionalIdentifier(defaultSchema(connection, args.value("schema"), config.username), "schema");
        TableInfo info = loadTableInfo(connection, schema, table);
        if (info.columns.isEmpty()) {
            throw new ToolException("TABLE_NOT_FOUND", "找不到指定表或当前账号没有读取权限");
        }

        Map<String, String> actualColumns = new LinkedHashMap<>();
        for (Map<String, Object> column : info.columns) {
            String name = String.valueOf(column.get("name"));
            actualColumns.put(name.toUpperCase(Locale.ROOT), name);
        }

        List<String> selected = new ArrayList<>();
        String columnArg = args.value("columns");
        if (columnArg == null || columnArg.isBlank()) {
            selected.addAll(actualColumns.values());
        } else {
            for (String requested : columnArg.split(",")) {
                String checked = checkedIdentifier(requested.trim(), "column");
                String actual = actualColumns.get(checked.toUpperCase(Locale.ROOT));
                if (actual == null) {
                    throw new ToolException("COLUMN_NOT_FOUND", "字段不存在: " + checked);
                }
                selected.add(actual);
            }
        }
        if (selected.isEmpty()) {
            throw new ToolException("INVALID_ARGUMENT", "至少选择一个字段");
        }

        List<Filter> filters = new ArrayList<>();
        for (String expression : args.values("filter")) {
            int split = expression.indexOf('=');
            if (split <= 0) {
                throw new ToolException("INVALID_FILTER", "过滤条件必须使用 COLUMN=VALUE 格式");
            }
            String requested = checkedIdentifier(expression.substring(0, split).trim(), "filter column");
            String actual = actualColumns.get(requested.toUpperCase(Locale.ROOT));
            if (actual == null) {
                throw new ToolException("COLUMN_NOT_FOUND", "过滤字段不存在: " + requested);
            }
            filters.add(new Filter(actual, expression.substring(split + 1)));
        }

        String metadataQuote = connection.getMetaData().getIdentifierQuoteString();
        final String identifierQuote = metadataQuote == null || metadataQuote.isBlank() ? "\"" : metadataQuote;
        String qualifiedTable = quote(schema, identifierQuote) + "." + quote(table, identifierQuote);
        StringBuilder sql = new StringBuilder("SELECT ");
        sql.append(String.join(", ", selected.stream().map(c -> quote(c, identifierQuote)).toList()));
        sql.append(" FROM ").append(qualifiedTable);
        if (!filters.isEmpty()) {
            sql.append(" WHERE ");
            sql.append(String.join(" AND ", filters.stream().map(f -> quote(f.column, identifierQuote) + " = ?").toList()));
        }

        List<Map<String, Object>> rows = new ArrayList<>();
        try (PreparedStatement statement = connection.prepareStatement(sql.toString())) {
            statement.setMaxRows(limit);
            statement.setQueryTimeout(QUERY_TIMEOUT_SECONDS);
            for (int i = 0; i < filters.size(); i++) statement.setString(i + 1, filters.get(i).value);
            try (ResultSet rs = statement.executeQuery()) {
                ResultSetMetaData rsMeta = rs.getMetaData();
                while (rs.next() && rows.size() < limit) {
                    Map<String, Object> row = new LinkedHashMap<>();
                    for (int i = 1; i <= rsMeta.getColumnCount(); i++) {
                        Object value = safeValue(rs, i, rsMeta.getColumnType(i));
                        row.put(rsMeta.getColumnLabel(i), value);
                    }
                    rows.add(row);
                }
            }
        } finally {
            connection.rollback();
        }

        Map<String, Object> data = new LinkedHashMap<>();
        data.put("operation", "read");
        data.put("schema", schema);
        data.put("table", table);
        data.put("columns", selected);
        data.put("rows", rows);
        data.put("returnedRows", rows.size());
        data.put("limit", limit);
        return success(data);
    }

    private static Object safeValue(ResultSet rs, int index, int sqlType) throws SQLException {
        if (sqlType == Types.BLOB || sqlType == Types.BINARY || sqlType == Types.VARBINARY || sqlType == Types.LONGVARBINARY) {
            byte[] bytes = rs.getBytes(index);
            return bytes == null ? null : "[BINARY " + bytes.length + " bytes]";
        }
        if (sqlType == Types.CLOB || sqlType == Types.NCLOB || sqlType == Types.LONGVARCHAR || sqlType == Types.LONGNVARCHAR) {
            String value = rs.getString(index);
            if (value != null && value.length() > 1000) return value.substring(0, 1000) + "...[TRUNCATED]";
            return value;
        }
        return rs.getObject(index);
    }

    private static TableInfo loadTableInfo(Connection connection, String schema, String table) throws SQLException {
        DatabaseMetaData meta = connection.getMetaData();
        List<Map<String, Object>> columns = new ArrayList<>();
        try (ResultSet rs = meta.getColumns(null, schema, table, "%")) {
            while (rs.next()) {
                Map<String, Object> column = new LinkedHashMap<>();
                column.put("name", rs.getString("COLUMN_NAME"));
                column.put("type", rs.getString("TYPE_NAME"));
                column.put("size", rs.getInt("COLUMN_SIZE"));
                column.put("nullable", rs.getInt("NULLABLE") != DatabaseMetaData.columnNoNulls);
                column.put("default", rs.getString("COLUMN_DEF"));
                column.put("remarks", rs.getString("REMARKS"));
                column.put("position", rs.getInt("ORDINAL_POSITION"));
                columns.add(column);
            }
        }
        columns.sort(Comparator.comparingInt(v -> ((Number) v.get("position")).intValue()));
        List<String> primaryKeys = new ArrayList<>();
        try (ResultSet rs = meta.getPrimaryKeys(null, schema, table)) {
            while (rs.next()) primaryKeys.add(rs.getString("COLUMN_NAME"));
        }
        return new TableInfo(columns, primaryKeys);
    }

    private static String defaultSchema(Connection connection, String requested, String username) {
        if (requested != null && !requested.isBlank()) return requested;
        try {
            String schema = connection.getSchema();
            if (schema != null && !schema.isBlank()) return schema;
        } catch (Throwable ignored) {
        }
        return username == null ? null : username.toUpperCase(Locale.ROOT);
    }

    private static String requiredIdentifier(Arguments args, String key) {
        String value = args.value(key);
        if (value == null || value.isBlank()) throw new ToolException("MISSING_ARGUMENT", "缺少 --" + key);
        return checkedIdentifier(value, key);
    }

    private static String checkedOptionalIdentifier(String value, String label) {
        if (value == null || value.isBlank()) throw new ToolException("MISSING_SCHEMA", "无法确定 schema，请提供 --schema");
        return checkedIdentifier(value, label);
    }

    private static String checkedIdentifier(String value, String label) {
        if (!IDENTIFIER.matcher(value).matches()) {
            throw new ToolException("INVALID_IDENTIFIER", label + " 只能包含字母、数字、下划线、$ 或 #，且不能以数字开头");
        }
        return value;
    }

    private static String quote(String identifier, String quote) {
        return quote + identifier.replace(quote, quote + quote) + quote;
    }

    private static Map<String, Object> success(Map<String, ?> data) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("status", "success");
        result.putAll(data);
        return result;
    }

    private static Map<String, Object> error(String code, String message) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("status", "error");
        result.put("errorCode", code);
        result.put("message", message);
        return result;
    }

    private static Map<String, Object> needsInput(Collection<String> missing, String message, Collection<String> candidates) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("status", "needs_input");
        result.put("missing", missing);
        result.put("message", message);
        if (candidates != null && !candidates.isEmpty()) result.put("candidates", candidates);
        return result;
    }

    private static String sanitize(String message, Config config) {
        if (message == null || message.isBlank()) return "操作失败";
        String safe = message;
        if (config != null) {
            for (String secret : List.of(config.password, config.url, config.username)) {
                if (secret != null && !secret.isBlank()) safe = safe.replace(secret, "[REDACTED]");
            }
        }
        safe = safe.replaceAll("jdbc:dm://[^\\s,;]+", "jdbc:dm://[REDACTED]");
        return safe;
    }

    private static String rootMessage(Throwable throwable) {
        Throwable current = throwable;
        while (current.getCause() != null && current.getCause() != current) current = current.getCause();
        return current.getMessage() == null ? current.getClass().getSimpleName() : current.getMessage();
    }

    private static void printJson(Object value) {
        System.out.println(Json.stringify(value));
    }

    private record Filter(String column, String value) {}
    private record TableInfo(List<Map<String, Object>> columns, List<String> primaryKeys) {}

    private static final class ToolException extends RuntimeException {
        final String code;
        ToolException(String code, String message) {
            super(message);
            this.code = code;
        }
    }

    private static final class Arguments {
        final String command;
        final Map<String, List<String>> options;

        private Arguments(String command, Map<String, List<String>> options) {
            this.command = command;
            this.options = options;
        }

        static Arguments parse(String[] args) {
            String command = null;
            Map<String, List<String>> options = new LinkedHashMap<>();
            for (int i = 0; i < args.length; i++) {
                String arg = args[i];
                if (!arg.startsWith("--")) {
                    if (command != null) throw new ToolException("INVALID_ARGUMENT", "只能指定一个操作");
                    command = arg;
                    continue;
                }
                String key = arg.substring(2);
                String value = "true";
                if (i + 1 < args.length && !args[i + 1].startsWith("--")) value = args[++i];
                options.computeIfAbsent(key, ignored -> new ArrayList<>()).add(value);
            }
            return new Arguments(command, options);
        }

        boolean has(String key) { return options.containsKey(key); }
        String value(String key) {
            List<String> values = options.get(key);
            return values == null || values.isEmpty() ? null : values.get(values.size() - 1);
        }
        List<String> values(String key) { return options.getOrDefault(key, List.of()); }
        int limit() {
            String raw = value("limit");
            if (raw == null) return DEFAULT_LIMIT;
            try {
                int limit = Integer.parseInt(raw);
                if (limit < 1 || limit > MAX_LIMIT) throw new NumberFormatException();
                return limit;
            } catch (NumberFormatException e) {
                throw new ToolException("INVALID_LIMIT", "--limit 必须在 1 到 " + MAX_LIMIT + " 之间");
            }
        }
    }

    private static final class ConfigResult {
        final Config config;
        final Map<String, Object> response;
        ConfigResult(Config config, Map<String, Object> response) {
            this.config = config;
            this.response = response;
        }
    }

    private static final class Config {
        final String url;
        final String username;
        final String password;
        final String driverClass;
        final Path driverJar;
        final Path configPath;

        private Config(String url, String username, String password, String driverClass, Path driverJar, Path configPath) {
            this.url = url;
            this.username = username;
            this.password = password;
            this.driverClass = driverClass;
            this.driverJar = driverJar;
            this.configPath = configPath;
        }

        static ConfigResult load(Arguments args) throws IOException {
            Path project = Paths.get(Objects.requireNonNullElse(args.value("project"), System.getProperty("user.dir")))
                    .toAbsolutePath().normalize();
            Path explicitConfig = args.value("config") == null ? null : resolve(project, args.value("config"));
            Path configPath = null;
            List<Path> configCandidates = new ArrayList<>();
            if (explicitConfig != null) {
                if (!Files.isRegularFile(explicitConfig)) {
                    return new ConfigResult(null, needsInput(List.of("config"), "指定的配置文件不存在", List.of(explicitConfig.toString())));
                }
                configPath = explicitConfig;
            } else {
                configCandidates = find(project, "generator.properties", null, 8);
                if (configCandidates.size() == 1) configPath = configCandidates.get(0);
                if (configCandidates.size() > 1) {
                    return new ConfigResult(null, needsInput(List.of("config"), "发现多个 generator.properties，请选择一个", strings(configCandidates)));
                }
            }

            Properties properties = new Properties();
            if (configPath != null) {
                try (InputStream input = Files.newInputStream(configPath)) {
                    properties.load(input);
                }
            }

            String rawUrl = env("DM_DB_URL", first(properties, URL_KEYS));
            String rawUsername = env("DM_DB_USERNAME", first(properties, USER_KEYS));
            String rawPassword = env("DM_DB_PASSWORD", first(properties, PASSWORD_KEYS));
            String rawDriverClass = env("DM_JDBC_DRIVER", first(properties, DRIVER_KEYS));
            List<String> unresolved = new ArrayList<>();
            String url = resolveValue(rawUrl, unresolved);
            String username = resolveValue(rawUsername, unresolved);
            String password = resolveValue(rawPassword, unresolved);
            String driverClass = resolveValue(rawDriverClass, unresolved);
            String jarValue = args.value("driver-jar");
            if (jarValue == null) jarValue = env("DM_JDBC_JAR", first(properties, DRIVER_JAR_KEYS));
            jarValue = resolveValue(jarValue, unresolved);

            LinkedHashSet<String> missing = new LinkedHashSet<>(unresolved);
            if (rawUrl == null || rawUrl.isBlank()) missing.add("url");
            if (rawUsername == null || rawUsername.isBlank()) missing.add("username");
            if (rawPassword == null || rawPassword.isBlank()) missing.add("password");
            if (!missing.isEmpty()) {
                String message = configPath == null
                        ? "项目中未找到 generator.properties，且连接信息不完整"
                        : "generator.properties 中的连接信息不完整";
                return new ConfigResult(null, needsInput(missing, message, List.of()));
            }
            if (!url.toLowerCase(Locale.ROOT).startsWith("jdbc:dm:")) {
                return new ConfigResult(null, error("NOT_DAMENG", "配置的 JDBC URL 不是达梦数据库"));
            }
            if (driverClass == null || driverClass.isBlank()) driverClass = "dm.jdbc.driver.DmDriver";

            Path driverJar = null;
            if (jarValue != null && !jarValue.isBlank()) {
                Path base = configPath == null ? project : configPath.getParent();
                driverJar = resolve(base, jarValue);
                if (!Files.isRegularFile(driverJar)) {
                    return new ConfigResult(null, needsInput(List.of("driverJar"), "指定的达梦 JDBC 驱动不存在", List.of(driverJar.toString())));
                }
            } else if (!classAvailable(driverClass)) {
                List<Path> jars = find(project, null, p -> {
                    String name = p.getFileName().toString().toLowerCase(Locale.ROOT);
                    return name.endsWith(".jar") && (name.startsWith("dmjdbcdriver") || name.equals("dmjdbcdriver.jar"));
                }, 4);
                if (jars.size() == 1) driverJar = jars.get(0);
                else if (jars.size() > 1) {
                    return new ConfigResult(null, needsInput(List.of("driverJar"), "发现多个达梦 JDBC 驱动，请选择一个", strings(jars)));
                } else {
                    return new ConfigResult(null, needsInput(List.of("driverJar"), "未找到达梦 JDBC 驱动，请提供 --driver-jar 或 DM_JDBC_JAR", List.of()));
                }
            }
            return new ConfigResult(new Config(url, username, password, driverClass, driverJar, configPath), null);
        }

        Connection connect() throws Exception {
            Properties connectionProperties = new Properties();
            connectionProperties.setProperty("user", username);
            connectionProperties.setProperty("password", password);
            if (driverJar != null) {
                URLClassLoader loader = new URLClassLoader(new URL[]{driverJar.toUri().toURL()}, DmReadonly.class.getClassLoader());
                Class<?> type = Class.forName(driverClass, true, loader);
                Driver driver = (Driver) type.getDeclaredConstructor().newInstance();
                Connection connection = driver.connect(url, connectionProperties);
                if (connection == null) throw new ToolException("CONNECTION_FAILED", "达梦驱动拒绝了当前 JDBC URL");
                return connection;
            }
            Class.forName(driverClass);
            return DriverManager.getConnection(url, connectionProperties);
        }

        private static String first(Properties properties, List<String> keys) {
            for (String key : keys) {
                String value = properties.getProperty(key);
                if (value != null && !value.isBlank()) return value.trim();
            }
            return null;
        }

        private static String env(String name, String fallback) {
            String value = System.getenv(name);
            return value == null || value.isBlank() ? fallback : value;
        }

        private static String resolveValue(String value, List<String> unresolved) {
            if (value == null) return null;
            Matcher matcher = PLACEHOLDER.matcher(value.trim());
            StringBuffer result = new StringBuffer();
            while (matcher.find()) {
                String name = matcher.group(1);
                String replacement = System.getenv(name);
                if ((replacement == null || replacement.isBlank()) && matcher.group(2) != null) replacement = matcher.group(2);
                if (replacement == null || replacement.isBlank()) {
                    unresolved.add(name);
                    replacement = "";
                }
                matcher.appendReplacement(result, Matcher.quoteReplacement(replacement));
            }
            matcher.appendTail(result);
            return result.toString().trim();
        }

        private static boolean classAvailable(String name) {
            try {
                Class.forName(name);
                return true;
            } catch (Throwable ignored) {
                return false;
            }
        }

        private static Path resolve(Path base, String value) {
            Path path = Paths.get(value);
            return (path.isAbsolute() ? path : base.resolve(path)).toAbsolutePath().normalize();
        }

        private static List<Path> find(Path root, String exactName, java.util.function.Predicate<Path> predicate, int maxDepth) throws IOException {
            if (!Files.isDirectory(root)) return List.of();
            try (Stream<Path> stream = Files.walk(root, maxDepth)) {
                return stream.filter(Files::isRegularFile)
                        .filter(path -> path.getParent() == null || Stream.of(root.relativize(path).toString().split("[/\\\\]"))
                                .noneMatch(SKIP_DIRS::contains))
                        .filter(path -> exactName != null ? path.getFileName().toString().equals(exactName) : predicate.test(path))
                        .sorted()
                        .toList();
            }
        }

        private static List<String> strings(List<Path> paths) {
            return paths.stream().map(Path::toString).toList();
        }
    }

    private static final class Json {
        static String stringify(Object value) {
            StringBuilder out = new StringBuilder();
            append(out, value);
            return out.toString();
        }

        private static void append(StringBuilder out, Object value) {
            if (value == null) {
                out.append("null");
            } else if (value instanceof Boolean || value instanceof Byte || value instanceof Short ||
                    value instanceof Integer || value instanceof Long || value instanceof Float ||
                    value instanceof Double || value instanceof BigDecimal) {
                out.append(value);
            } else if (value instanceof Map<?, ?> map) {
                out.append('{');
                boolean first = true;
                for (Map.Entry<?, ?> entry : map.entrySet()) {
                    if (!first) out.append(',');
                    first = false;
                    appendString(out, String.valueOf(entry.getKey()));
                    out.append(':');
                    append(out, entry.getValue());
                }
                out.append('}');
            } else if (value instanceof Collection<?> collection) {
                out.append('[');
                boolean first = true;
                for (Object item : collection) {
                    if (!first) out.append(',');
                    first = false;
                    append(out, item);
                }
                out.append(']');
            } else if (value.getClass().isArray()) {
                append(out, Arrays.asList((Object[]) value));
            } else if (value instanceof TemporalAccessor) {
                appendString(out, value.toString());
            } else {
                appendString(out, String.valueOf(value));
            }
        }

        private static void appendString(StringBuilder out, String value) {
            out.append('"');
            for (int i = 0; i < value.length(); i++) {
                char c = value.charAt(i);
                switch (c) {
                    case '"' -> out.append("\\\"");
                    case '\\' -> out.append("\\\\");
                    case '\b' -> out.append("\\b");
                    case '\f' -> out.append("\\f");
                    case '\n' -> out.append("\\n");
                    case '\r' -> out.append("\\r");
                    case '\t' -> out.append("\\t");
                    default -> {
                        if (c < 0x20) out.append(String.format("\\u%04x", (int) c));
                        else out.append(c);
                    }
                }
            }
            out.append('"');
        }
    }
}
