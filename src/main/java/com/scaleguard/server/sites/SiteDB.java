package com.scaleguard.server.sites;

import com.scaleguard.server.db.ConnectionUtil;
import com.scaleguard.server.db.DBManager;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.sql.Connection;
import java.sql.Statement;

public class SiteDB extends DBManager<SiteRow> {

    private static final Logger LOG = LoggerFactory.getLogger(SiteDB.class);
    private volatile boolean inited;

    private SiteDB() {
        super("sites");
        try {
            init();
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    private static final SiteDB INSTANCE = new SiteDB();

    public static SiteDB getInstance() {
        return INSTANCE;
    }

    @Override
    public void init() throws Exception {
        if (inited) return;
        String num = ConnectionUtil.isPostgres() ? "bigint" : "integer";
        try (Connection c = ConnectionUtil.getConnection(); Statement st = c.createStatement()) {
            st.setQueryTimeout(30);
            st.executeUpdate("CREATE TABLE IF NOT EXISTS sites (id text PRIMARY KEY, name text NOT NULL, payload text, uts "
                    + num + ", mts " + num + ")");
            inited = true;
        } catch (Exception e) {
            LOG.error("Failed to initialise sites table: {}", e.getMessage(), e);
        }
    }
}
