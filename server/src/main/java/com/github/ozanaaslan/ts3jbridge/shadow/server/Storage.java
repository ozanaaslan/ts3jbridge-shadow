package com.github.ozanaaslan.ts3jbridge.shadow.server;

import com.fasterxml.jackson.annotation.JsonAutoDetect;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.data.domain.Sort;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;

/** Keeps {@link State} in the database. */
@Component
class Storage {

    /** One row, by its table and ID. */
    private record Row(Class<?> table, Object id) {}

    /** What is different from the last time: copies, so that writing them needs no lock. */
    static final class Changes {
        private final Map<Row, String> now = new HashMap<>();
        private final Map<Row, Object> save = new LinkedHashMap<>();
        private final Set<Row> delete = new HashSet<>();
    }

    private final JsonMapper json = JsonMapper.builder().changeDefaultVisibility(v -> v.withFieldVisibility(JsonAutoDetect.Visibility.ANY)).build();
    private final Map<Class<?>, JpaRepository<?, ?>> tables = new LinkedHashMap<>();
    private final TransactionTemplate transaction;
    private Map<Row, String> written = Map.of();

    Storage(Tables.Servers servers, Tables.Channels channels, Tables.Groups groups, Tables.Members members, Tables.Bans bans, Tables.Keys keys, Tables.Mails mails, Tables.Rules rules, Tables.Expectations expected,
            PlatformTransactionManager transactions) {
        tables.put(State.Server.class, servers);
        tables.put(State.Channel.class, channels);
        tables.put(State.Group.class, groups);
        tables.put(State.Member.class, members);
        tables.put(State.Ban.class, bans);
        tables.put(State.Key.class, keys);
        tables.put(State.Mail.class, mails);
        tables.put(State.Rule.class, rules);
        tables.put(State.Expected.class, expected);
        transaction = new TransactionTemplate(transactions);
    }

    @SuppressWarnings("unchecked")
    private <T> List<T> all(Class<T> type, String order) {
        return ((JpaRepository<T, ?>) tables.get(type)).findAll(Sort.by(order));
    }

    /** @return null at the first start */
    synchronized State read() {
        State s = transaction.execute(t -> {
            List<State.Server> server = all(State.Server.class, "id");
            if (server.isEmpty()) {
                return null;
            }
            State x = new State();
            x.server = server.get(0);
            all(State.Channel.class, "id").forEach(c -> x.channels.add(copy(c)));
            all(State.Group.class, "id").forEach(g -> x.groups.add(copy(g)));
            all(State.Member.class, "id").forEach(m -> x.members.put(m.id, copy(m)));
            all(State.Mail.class, "id").forEach(m -> x.mails.add(copy(m)));
            all(State.Rule.class, "id").forEach(r -> x.rules.add(copy(r)));
            all(State.Ban.class, "id").forEach(b -> x.bans.add(copy(b)));
            all(State.Expected.class, "teamSpeak").forEach(e -> x.expected.put(e.teamSpeak, copy(e)));
            all(State.Key.class, "hash").forEach(k -> x.keys.put(k.hash, copy(k)));
            return x;
        });
        if (s != null) {
            written = changes(s).now;
        }
        return s;
    }

    /** Without Hibernate's own collections. */
    @SuppressWarnings("unchecked")
    private <T> T copy(T row) {
        return (T) json.readValue(json.writeValueAsString(row), row.getClass());
    }

    synchronized Changes changes(State s) {
        Changes c = new Changes();
        add(c, s.server.id, s.server);
        s.channels.forEach(x -> add(c, x.id, x));
        s.groups.forEach(x -> add(c, x.id, x));
        s.members.values().forEach(x -> add(c, x.id, x));
        s.bans.forEach(x -> add(c, x.id, x));
        s.mails.forEach(x -> add(c, x.id, x));
        s.rules.forEach(x -> add(c, x.id, x));
        s.expected.values().forEach(x -> add(c, x.teamSpeak, x));
        s.keys.values().forEach(x -> add(c, x.hash, x));
        c.delete.addAll(written.keySet());
        c.delete.removeAll(c.now.keySet());
        return c;
    }

    private void add(Changes c, Object id, Object row) {
        Row r = new Row(row.getClass(), id);
        String text = json.writeValueAsString(row);
        c.now.put(r, text);
        if (!text.equals(written.get(r))) {
            c.save.put(r, json.readValue(text, row.getClass()));
        }
    }

    /** All or nothing. */
    @SuppressWarnings("unchecked")
    synchronized void write(Changes c) {
        if (!c.save.isEmpty() || !c.delete.isEmpty()) {
            transaction.executeWithoutResult(t -> {
                c.save.forEach((row, value) -> ((JpaRepository<Object, Object>) tables.get(row.table())).save(value));
                c.delete.forEach(row -> ((JpaRepository<Object, Object>) tables.get(row.table())).deleteById(row.id()));
            });
        }
        written = c.now;
    }

    // ---- files

    /** Makes the folder, for nobody else to read. */
    static void folder(Path folder) throws IOException {
        if (!Files.isDirectory(folder)) {
            Files.createDirectories(folder);
            only(folder, "rwx------");
        }
    }

    static void onlyOwner(Path file) throws IOException {
        only(file, "rw-------");
    }

    private static void only(Path file, String rights) throws IOException {
        if (file.getFileSystem().supportedFileAttributeViews().contains("posix")) {
            Files.setPosixFilePermissions(file, PosixFilePermissions.fromString(rights));
        }
    }
}
