package miru;

import static miru.Codec.JSON;

import java.sql.*;
import java.util.*;
import static miru.Pipeline.*;

final class LocalStore implements Sink {
    private final String url;

    LocalStore(String path) throws SQLException {
        url = "jdbc:sqlite:" + path;
        try (var db = DriverManager.getConnection(url); var sql = db.createStatement()) {
            sql.execute("""
                CREATE TABLE IF NOT EXISTS samples (
                  id INTEGER PRIMARY KEY, source TEXT, application TEXT,
                  resource TEXT, metric TEXT, observed_at TEXT, payload TEXT)
                """);
            sql.execute("CREATE INDEX IF NOT EXISTS signal_lookup ON samples(application,source,resource,metric,id)");
        }
    }

    public void ingest(List<Signal> signals) throws Exception {
        try (var db = DriverManager.getConnection(url);
             var stmt = db.prepareStatement("""
                 INSERT INTO samples(source,application,resource,metric,observed_at,payload)
                 VALUES (?,?,?,?,?,?)
                 """)) {
            db.setAutoCommit(false);
            for (var s : signals) {
                stmt.setString(1, s.source());
                stmt.setString(2, s.application());
                stmt.setString(3, s.resource());
                stmt.setString(4, s.metric());
                stmt.setString(5, s.observed_at());
                stmt.setString(6, JSON.writeValueAsString(s));
                stmt.addBatch();
            }
            stmt.executeBatch();
            db.commit();
        }
    }

    List<Signal> latest() throws Exception {
        var rows = new ArrayList<Signal>();
        try (var db = DriverManager.getConnection(url); var stmt = db.createStatement();
             var rs = stmt.executeQuery("""
                 SELECT payload FROM samples WHERE id IN
                   (SELECT max(id) FROM samples GROUP BY application,source,resource,metric)
                 ORDER BY source,resource,metric
                 """)) {
            while (rs.next()) rows.add(JSON.readValue(rs.getString(1), Signal.class));
        }
        return rows;
    }
}
