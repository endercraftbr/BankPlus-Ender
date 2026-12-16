package me.pulsi_.bankplus.sql;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import me.pulsi_.bankplus.BankPlus;
import me.pulsi_.bankplus.bankSystem.BankRegistry;
import me.pulsi_.bankplus.economy.BPEconomy;
import me.pulsi_.bankplus.utils.BPLogger;
import me.pulsi_.bankplus.values.ConfigValues;
import org.bukkit.OfflinePlayer;

import java.io.File;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.function.Consumer;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;

public class BPSQL {

    public enum SQLSearch {
        BANK_LEVEL,
        DEBT,
        INTEREST,
        MONEY
    }

    public static String GET_TABLE_ARGUMENTS() {
        return "uuid varchar(255)," +
                "account_name varchar(255) DEFAULT ''," +
                "bank_level varchar(255) DEFAULT '1'," +
                "money TEXT," +
                "interest TEXT," +
                "debt TEXT," +
                "PRIMARY KEY (uuid)";
    }

    /**
     * Money/interest/debt are stored as plain-string BigDecimals. Compound interest
     * math can produce fractional tails hundreds of digits long, so we cap the scale
     * before persisting to keep values bounded and avoid VARCHAR truncation on legacy
     * schemas that haven't been migrated to TEXT yet.
     */
    private static final int PERSIST_SCALE = 8;

    private static String persistable(BigDecimal value) {
        if (value == null)
            return "0";
        if (value.scale() > PERSIST_SCALE)
            value = value.setScale(PERSIST_SCALE, java.math.RoundingMode.HALF_UP);
        return value.toPlainString();
    }

    public static String GET_DEFAULT_PLAYER_ARGUMENTS(OfflinePlayer p, String bankName) {
        return "'" + p.getUniqueId() + "','" +
                p.getName() + "'," +
                "'1','" +
                (ConfigValues.getMainGuiName().equals(bankName) ? ConfigValues.getStartAmount() : "0") + "','" +
                "0','" +
                "0'";
    }

    private static HikariDataSource dataSource;

    public static Connection getConnection() throws SQLException {
        if (dataSource == null)
            throw new SQLException("DataSource is null");
        return dataSource.getConnection();
    }

    public static void disconnect() {
        if (dataSource != null) {
            dataSource.close();
            dataSource = null;
            BPLogger.Console.info("Database disconnected.");
        }
    }

    public static int getBankLevel(OfflinePlayer player, String bankName) {
        String level = get(player, bankName, SQLSearch.BANK_LEVEL);
        if (level.isEmpty())
            return 0;
        return Integer.parseInt(level);
    }

    public static BigDecimal getDebt(OfflinePlayer player, String bankName) {
        String debt = get(player, bankName, SQLSearch.DEBT);
        if (debt.isEmpty())
            return BigDecimal.ZERO;
        return new BigDecimal(debt);
    }

    public static BigDecimal getInterest(OfflinePlayer player, String bankName) {
        String interest = get(player, bankName, SQLSearch.INTEREST);
        if (interest.isEmpty())
            return BigDecimal.ZERO;
        return new BigDecimal(interest);
    }

    public static BigDecimal getMoney(OfflinePlayer player, String bankName) {
        String money = get(player, bankName, SQLSearch.MONEY);
        if (money.isEmpty())
            return BigDecimal.ZERO;
        return new BigDecimal(money);
    }

    public static void setBankLevel(OfflinePlayer player, String bankName, BigDecimal newValue) {
        set(player, bankName, SQLSearch.BANK_LEVEL, newValue.toPlainString());
    }

    public static void setDebt(OfflinePlayer player, String bankName, BigDecimal newValue) {
        set(player, bankName, SQLSearch.DEBT, persistable(newValue));
    }

    public static void setInterest(OfflinePlayer player, String bankName, BigDecimal newValue) {
        set(player, bankName, SQLSearch.INTEREST, persistable(newValue));
    }

    public static void setMoney(OfflinePlayer player, String bankName, BigDecimal newValue) {
        set(player, bankName, SQLSearch.MONEY, persistable(newValue));
    }

    public static void savePlayer(OfflinePlayer player, BPEconomy bankEconomy) {
        String bankName = bankEconomy.getOriginBank().getIdentifier();
        if (!bankEconomy.isPlayerLoaded(player)) {
            BPLogger.Console.warn("Skipping save for player " + player.getName() + " in bank " + bankName
                    + " because the local holder is not loaded.");
            return;
        }

        int level = bankEconomy.getBankLevel(player);
        String debt = persistable(bankEconomy.getDebt(player));
        String money = persistable(bankEconomy.getBankBalance(player));

        String insert = "INSERT INTO " + bankName + " (uuid, bank_level, debt, money) VALUES('" +
                player.getUniqueId() + "', '" + level + "', '" + debt + "', '" + money + "')";

        String setQuery = "bank_level='" + level + "', debt='" + debt + "', money='" + money + "'";

        String query;
        if (ConfigValues.isMySqlEnabled())
            query = insert + " ON DUPLICATE KEY UPDATE " + setQuery;
        else
            query = insert + " ON CONFLICT(uuid) DO UPDATE SET " + setQuery;

        try (Connection connection = getConnection();
                PreparedStatement ps = connection.prepareStatement(query)) {
            ps.executeUpdate();
        } catch (SQLException e) {
            BPLogger.Console.error(e, "Cannot save player " + player.getName() + " in bank " + bankName + ".");
        }
    }

    public static boolean isRegistered(OfflinePlayer player, String bankName) {
        String query = "SELECT 1 FROM " + bankName + " WHERE uuid='" + player.getUniqueId() + "' LIMIT 1";
        try (Connection connection = getConnection();
                PreparedStatement ps = connection.prepareStatement(query);
                ResultSet set = ps.executeQuery()) {
            return set.next();
        } catch (SQLException e) {
            BPLogger.Console.error(e,
                    "Cannot check if player " + player.getName() + " is registered in the bank " + bankName + ".");
            return false;
        }
    }

    public static void fillRecords(OfflinePlayer player) {
        if (ConfigValues.isMySqlEnabled()) {
            for (String bank : BPEconomy.nameList()) {
                String query = "INSERT IGNORE INTO " + bank + " VALUES (" + GET_DEFAULT_PLAYER_ARGUMENTS(player, bank)
                        + ")";
                try (Connection connection = getConnection();
                        PreparedStatement ps = connection.prepareStatement(query)) {
                    ps.executeUpdate();
                } catch (SQLException e) {
                    BPLogger.Console.error(e,
                            "Cannot insert base value in bank " + bank + " for player " + player.getName() + ".");
                }
            }
        } else {
            for (String bank : BPEconomy.nameList()) {
                String query = "INSERT OR IGNORE INTO " + bank + " VALUES ("
                        + GET_DEFAULT_PLAYER_ARGUMENTS(player, bank) + ")";
                try (Connection connection = getConnection();
                        PreparedStatement ps = connection.prepareStatement(query)) {
                    ps.executeUpdate();
                } catch (SQLException e) {
                    BPLogger.Console.error(e,
                            "Cannot insert base value in bank " + bank + " for player " + player.getName() + ".");
                }
            }
        }
    }

    public static BigDecimal atomicModifyBalance(OfflinePlayer player, String bankName, BigDecimal amount,
            boolean add) {
        String uuid = player.getUniqueId().toString();
        try (Connection connection = getConnection()) {
            boolean autoCommit = connection.getAutoCommit();
            connection.setAutoCommit(false);
            try {
                String selectQuery = "SELECT money FROM " + bankName + " WHERE uuid='" + uuid + "'"
                        + (ConfigValues.isMySqlEnabled() ? " FOR UPDATE" : "");
                BigDecimal current = BigDecimal.ZERO;

                try (PreparedStatement ps = connection.prepareStatement(selectQuery);
                        ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) {
                        String moneyStr = rs.getString("money");
                        if (moneyStr != null && !moneyStr.isEmpty())
                            current = new BigDecimal(moneyStr);
                    } else {
                        fillRecords(player);
                    }
                }

                BigDecimal newValue = add ? current.add(amount) : current.subtract(amount);
                if (newValue.compareTo(BigDecimal.ZERO) < 0)
                    newValue = BigDecimal.ZERO;

                String updateQuery = "UPDATE " + bankName + " SET money='" + persistable(newValue) + "' WHERE uuid='"
                        + uuid + "'";
                try (PreparedStatement updatePs = connection.prepareStatement(updateQuery)) {
                    updatePs.executeUpdate();
                }

                connection.commit();
                return newValue;
            } catch (SQLException e) {
                connection.rollback();
                throw e;
            } finally {
                connection.setAutoCommit(autoCommit);
            }
        } catch (SQLException e) {
            BPLogger.Console.error(e,
                    "Cannot atomically modify money for player " + player.getName() + " in bank " + bankName + ".");
            return BPEconomy.get(bankName).getBankBalance(player);
        }
    }

    public static void atomicAddOfflineInterest(OfflinePlayer player, String bankName, BigDecimal addedMoney,
            BigDecimal addedInterest) {
        String uuid = player.getUniqueId().toString();
        try (Connection connection = getConnection()) {
            boolean autoCommit = connection.getAutoCommit();
            connection.setAutoCommit(false);
            try {
                String selectQuery = "SELECT money, interest FROM " + bankName + " WHERE uuid='" + uuid + "'"
                        + (ConfigValues.isMySqlEnabled() ? " FOR UPDATE" : "");
                BigDecimal curMoney = BigDecimal.ZERO;
                BigDecimal curInterest = BigDecimal.ZERO;

                try (PreparedStatement ps = connection.prepareStatement(selectQuery);
                        ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) {
                        String mStr = rs.getString("money");
                        if (mStr != null && !mStr.isEmpty())
                            curMoney = new BigDecimal(mStr);
                        String iStr = rs.getString("interest");
                        if (iStr != null && !iStr.isEmpty())
                            curInterest = new BigDecimal(iStr);
                    } else {
                        fillRecords(player);
                    }
                }

                BigDecimal newMoney = curMoney.add(addedMoney);
                BigDecimal newInterest = curInterest.add(addedInterest);

                String updateQuery = "UPDATE " + bankName + " SET money='" + persistable(newMoney) + "', interest='"
                        + persistable(newInterest) + "' WHERE uuid='" + uuid + "'";
                try (PreparedStatement up = connection.prepareStatement(updateQuery)) {
                    up.executeUpdate();
                }
                connection.commit();
            } catch (SQLException e) {
                connection.rollback();
                throw e;
            } finally {
                connection.setAutoCommit(autoCommit);
            }
        } catch (SQLException e) {
            BPLogger.Console.error(e, "Cannot atomically update offline interest for player " + player.getName());
        }
    }

    public static void atomicAddInterest(OfflinePlayer player, String bankName, BigDecimal addedInterest) {
        String uuid = player.getUniqueId().toString();
        try (Connection connection = getConnection()) {
            boolean autoCommit = connection.getAutoCommit();
            connection.setAutoCommit(false);
            try {
                String selectQuery = "SELECT interest FROM " + bankName + " WHERE uuid='" + uuid + "'"
                        + (ConfigValues.isMySqlEnabled() ? " FOR UPDATE" : "");
                BigDecimal curInterest = BigDecimal.ZERO;

                try (PreparedStatement ps = connection.prepareStatement(selectQuery);
                        ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) {
                        String iStr = rs.getString("interest");
                        if (iStr != null && !iStr.isEmpty())
                            curInterest = new BigDecimal(iStr);
                    } else {
                        fillRecords(player);
                    }
                }

                BigDecimal newInterest = curInterest.add(addedInterest);

                String updateQuery = "UPDATE " + bankName + " SET interest='"
                        + persistable(newInterest) + "' WHERE uuid='" + uuid + "'";
                try (PreparedStatement up = connection.prepareStatement(updateQuery)) {
                    up.executeUpdate();
                }
                connection.commit();
            } catch (SQLException e) {
                connection.rollback();
                throw e;
            } finally {
                connection.setAutoCommit(autoCommit);
            }
        } catch (SQLException e) {
            BPLogger.Console.error(e, "Cannot atomically update interest column for player " + player.getName());
        }
    }

    public static BigDecimal atomicSetBalance(OfflinePlayer player, String bankName, BigDecimal newBalance) {
        String uuid = player.getUniqueId().toString();
        try (Connection connection = getConnection()) {
            boolean autoCommit = connection.getAutoCommit();
            connection.setAutoCommit(false);
            try {
                String selectQuery = "SELECT money FROM " + bankName + " WHERE uuid='" + uuid + "'"
                        + (ConfigValues.isMySqlEnabled() ? " FOR UPDATE" : "");
                try (PreparedStatement ps = connection.prepareStatement(selectQuery);
                        ResultSet rs = ps.executeQuery()) {
                    if (!rs.next())
                        fillRecords(player);
                }

                if (newBalance.compareTo(BigDecimal.ZERO) < 0)
                    newBalance = BigDecimal.ZERO;

                String updateQuery = "UPDATE " + bankName + " SET money='" + persistable(newBalance)
                        + "' WHERE uuid='" + uuid + "'";
                try (PreparedStatement updatePs = connection.prepareStatement(updateQuery)) {
                    updatePs.executeUpdate();
                }

                connection.commit();
                return newBalance;
            } catch (SQLException e) {
                connection.rollback();
                throw e;
            } finally {
                connection.setAutoCommit(autoCommit);
            }
        } catch (SQLException e) {
            BPLogger.Console.error(e,
                    "Cannot atomically set money for player " + player.getName() + " in bank " + bankName + ".");
            return BPEconomy.get(bankName).getBankBalance(player);
        }
    }

    public static BigDecimal atomicSetDebt(OfflinePlayer player, String bankName, BigDecimal newDebt) {
        String uuid = player.getUniqueId().toString();
        try (Connection connection = getConnection()) {
            boolean autoCommit = connection.getAutoCommit();
            connection.setAutoCommit(false);
            try {
                String selectQuery = "SELECT debt FROM " + bankName + " WHERE uuid='" + uuid + "'"
                        + (ConfigValues.isMySqlEnabled() ? " FOR UPDATE" : "");
                try (PreparedStatement ps = connection.prepareStatement(selectQuery);
                        ResultSet rs = ps.executeQuery()) {
                    if (!rs.next())
                        fillRecords(player);
                }

                if (newDebt.compareTo(BigDecimal.ZERO) < 0)
                    newDebt = BigDecimal.ZERO;

                String updateQuery = "UPDATE " + bankName + " SET debt='" + persistable(newDebt) + "' WHERE uuid='"
                        + uuid + "'";
                try (PreparedStatement updatePs = connection.prepareStatement(updateQuery)) {
                    updatePs.executeUpdate();
                }

                connection.commit();
                return newDebt;
            } catch (SQLException e) {
                connection.rollback();
                throw e;
            } finally {
                connection.setAutoCommit(autoCommit);
            }
        } catch (SQLException e) {
            BPLogger.Console.error(e,
                    "Cannot atomically set debt for player " + player.getName() + " in bank " + bankName + ".");
            return BPEconomy.get(bankName).getDebt(player);
        }
    }

    public static int atomicSetBankLevel(OfflinePlayer player, String bankName, int newLevel) {
        String uuid = player.getUniqueId().toString();
        try (Connection connection = getConnection()) {
            boolean autoCommit = connection.getAutoCommit();
            connection.setAutoCommit(false);
            try {
                String selectQuery = "SELECT bank_level FROM " + bankName + " WHERE uuid='" + uuid + "'"
                        + (ConfigValues.isMySqlEnabled() ? " FOR UPDATE" : "");
                try (PreparedStatement ps = connection.prepareStatement(selectQuery);
                        ResultSet rs = ps.executeQuery()) {
                    if (!rs.next())
                        fillRecords(player);
                }

                if (newLevel < 1)
                    newLevel = 1;

                String updateQuery = "UPDATE " + bankName + " SET bank_level='" + newLevel + "' WHERE uuid='" + uuid
                        + "'";
                try (PreparedStatement updatePs = connection.prepareStatement(updateQuery)) {
                    updatePs.executeUpdate();
                }

                connection.commit();
                return newLevel;
            } catch (SQLException e) {
                connection.rollback();
                throw e;
            } finally {
                connection.setAutoCommit(autoCommit);
            }
        } catch (SQLException e) {
            BPLogger.Console.error(e,
                    "Cannot atomically set level for player " + player.getName() + " in bank " + bankName + ".");
            return BPEconomy.get(bankName).getBankLevel(player);
        }
    }

    public static void streamRegisteredUuids(String bankName, int pageSize, Consumer<List<UUID>> pageConsumer,
            Runnable onComplete, Consumer<Throwable> onError) {
        String lastUuid = "";
        try (Connection connection = getConnection()) {
            while (true) {
                String query = "SELECT uuid FROM " + bankName + " WHERE uuid > ? ORDER BY uuid LIMIT ?";
                List<UUID> page = new ArrayList<>(pageSize);

                try (PreparedStatement ps = connection.prepareStatement(query)) {
                    ps.setString(1, lastUuid);
                    ps.setInt(2, pageSize);
                    try (ResultSet rs = ps.executeQuery()) {
                        while (rs.next()) {
                            String raw = rs.getString("uuid");
                            if (raw == null || raw.isEmpty())
                                continue;
                            try {
                                UUID uuid = UUID.fromString(raw);
                                page.add(uuid);
                                lastUuid = raw;
                            } catch (IllegalArgumentException ignored) {
                                // Ignore malformed UUID rows to keep the stream alive.
                            }
                        }
                    }
                }

                if (page.isEmpty())
                    break;

                pageConsumer.accept(page);
                if (page.size() < pageSize)
                    break;
            }
            onComplete.run();
        } catch (Throwable throwable) {
            onError.accept(throwable);
        }
    }

    public static long getNextInterestTime() {
        if (!ConfigValues.isMySqlEnabled())
            return 0;
        String query = "SELECT value_string FROM bankplus_meta WHERE key_name='next_interest_time'";
        try (Connection connection = getConnection();
                PreparedStatement ps = connection.prepareStatement(query);
                ResultSet set = ps.executeQuery()) {
            if (set.next()) {
                String val = set.getString("value_string");
                if (val != null && !val.isEmpty())
                    return Long.parseLong(val);
            }
        } catch (SQLException e) {
            BPLogger.Console.error(e, "Cannot get next interest time");
        }
        return 0;
    }

    public static void setNextInterestTime(long time) {
        if (!ConfigValues.isMySqlEnabled())
            return;
        String update = "INSERT INTO bankplus_meta (key_name, value_string, last_update) VALUES ('next_interest_time', ?, ?) ON DUPLICATE KEY UPDATE value_string=?, last_update=?";
        long now = System.currentTimeMillis();
        try (Connection connection = getConnection();
                PreparedStatement ps = connection.prepareStatement(update)) {
            String val = String.valueOf(time);
            ps.setString(1, val);
            ps.setLong(2, now);
            ps.setString(3, val);
            ps.setLong(4, now);
            ps.executeUpdate();
        } catch (SQLException e) {
            BPLogger.Console.error(e, "Cannot set next interest time");
        }
    }

    public static boolean tryLockInterest() {
        if (!ConfigValues.isMySqlEnabled() || !ConfigValues.isMultiInstanceEnabled())
            return true;
        long now = System.currentTimeMillis();
        long lockTimeout = now - 60000; // 1 minute timeout

        try (Connection connection = getConnection()) {
            boolean autoCommit = connection.getAutoCommit();
            connection.setAutoCommit(false);
            try {
                String select = "SELECT value_string, last_update FROM bankplus_meta WHERE key_name='interest_lock' FOR UPDATE";
                try (PreparedStatement ps = connection.prepareStatement(select);
                        ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) {
                        long lastUpdate = rs.getLong("last_update");
                        if (lastUpdate > lockTimeout) {
                            connection.rollback();
                            return false; // Lock already held and not expired
                        }
                    }
                }

                String update = "INSERT INTO bankplus_meta (key_name, value_string, last_update) VALUES ('interest_lock', ?, ?) ON DUPLICATE KEY UPDATE value_string=?, last_update=?";
                try (PreparedStatement ps = connection.prepareStatement(update)) {
                    String instanceId = ConfigValues.getMultiInstanceNode();
                    ps.setString(1, instanceId);
                    ps.setLong(2, now);
                    ps.setString(3, instanceId);
                    ps.setLong(4, now);
                    ps.executeUpdate();
                }
                connection.commit();
                return true;
            } catch (SQLException e) {
                connection.rollback();
                throw e;
            } finally {
                connection.setAutoCommit(autoCommit);
            }
        } catch (SQLException e) {
            BPLogger.Console.error(e, "Cannot try lock interest");
            return false;
        }
    }

    /**
     * Widen money/interest/debt from legacy varchar(255) to TEXT so compound-interest
     * BigDecimals with long fractional tails no longer trip "Data too long" errors.
     * Idempotent: re-running on an already-migrated table is a no-op.
     */
    private static void migrateLegacyVarcharColumns(Connection connection, String bankName) {
        String[] columns = { "money", "interest", "debt" };
        for (String col : columns) {
            String alter = "ALTER TABLE " + bankName + " MODIFY COLUMN " + col + " TEXT";
            try (PreparedStatement ps = connection.prepareStatement(alter)) {
                ps.execute();
            } catch (SQLException e) {
                BPLogger.Console.warn("Could not widen column " + col + " on " + bankName + ": " + e.getMessage());
            }
        }
    }

    public static class MySQL {
        public static void connect() {
            if (dataSource != null) {
                BPLogger.Console.warn("MySQL is already connected.");
                return;
            }

            String host = ConfigValues.getMySqlHost();
            String port = ConfigValues.getMySqlPort();
            String database = ConfigValues.getMySqlDatabase();

            HikariConfig config = new HikariConfig();
            config.setJdbcUrl("jdbc:mysql://" + host + ":" + port + "/" + database + "?useSSL="
                    + ConfigValues.isMySqlUsingSSL() + "&autoReconnect=true");
            config.setUsername(ConfigValues.getMySqlUsername());
            config.setPassword(ConfigValues.getMySqlPassword());
            config.setMaximumPoolSize(10);
            config.setConnectionTimeout(10000);

            dataSource = new HikariDataSource(config);

            try (Connection connection = getConnection()) {
                String metaTable = "CREATE TABLE IF NOT EXISTS bankplus_meta (key_name VARCHAR(64) PRIMARY KEY, value_string TEXT, last_update BIGINT)";
                try (PreparedStatement ps = connection.prepareStatement(metaTable)) {
                    ps.execute();
                }

                for (String bankName : BPEconomy.nameList()) {
                    String query = "CREATE TABLE IF NOT EXISTS " + bankName + " (" + GET_TABLE_ARGUMENTS() + ")";
                    try (PreparedStatement ps = connection.prepareStatement(query)) {
                        ps.execute();
                    }
                    migrateLegacyVarcharColumns(connection, bankName);
                }
            } catch (SQLException e) {
                BPLogger.Console.error(e, "Could not setup MySQL database.");
            }
            BPLogger.Console.info("MySQL database successfully connected with HikariCP.");
        }
    }

    public static class SQLite {
        public static void connect() {
            if (dataSource != null) {
                BPLogger.Console.warn("SQLite is already connected.");
                return;
            }

            File dbFile = new File(BankPlus.INSTANCE().getDataFolder(), "data.db");
            if (!dbFile.getParentFile().exists())
                dbFile.getParentFile().mkdirs();

            HikariConfig config = new HikariConfig();
            config.setJdbcUrl("jdbc:sqlite:" + dbFile.getAbsolutePath());
            config.setMaximumPoolSize(1);
            config.setConnectionTimeout(10000);

            dataSource = new HikariDataSource(config);

            try (Connection connection = getConnection()) {
                String metaTable = "CREATE TABLE IF NOT EXISTS bankplus_meta (key_name VARCHAR(64) PRIMARY KEY, value_string TEXT, last_update BIGINT)";
                try (PreparedStatement ps = connection.prepareStatement(metaTable)) {
                    ps.execute();
                }

                for (String bankName : BPEconomy.nameList()) {
                    String query = "CREATE TABLE IF NOT EXISTS " + bankName + " (" + GET_TABLE_ARGUMENTS() + ")";
                    try (PreparedStatement ps = connection.prepareStatement(query)) {
                        ps.execute();
                    }
                }
            } catch (SQLException e) {
                BPLogger.Console.error(e, "Could not setup SQLite database.");
                return;
            }
            BPLogger.Console.info("SQLite successfully connected with HikariCP.");
        }
    }

    private static String get(OfflinePlayer player, String bankName, SQLSearch search) {
        String columnName;
        switch (search) {
            case BANK_LEVEL -> columnName = "bank_level";
            case DEBT -> columnName = "debt";
            case INTEREST -> columnName = "interest";
            case MONEY -> columnName = "money";
            default -> {
                BPLogger.Console.warn("Invalid SQLSearch specified as parameter for query.");
                return "";
            }
        }

        String query = "SELECT " + columnName + " FROM " + bankName + " WHERE uuid='" + player.getUniqueId() + "'";

        try (Connection connection = getConnection();
                PreparedStatement ps = connection.prepareStatement(query);
                ResultSet set = ps.executeQuery()) {
            if (set.next()) {
                return set.getString(columnName);
            }
        } catch (SQLException e) {
            BPLogger.Console.error(e, "Could not get data for player " + player.getName() + ".");
        }
        return "";
    }

    private static void set(OfflinePlayer player, String bankName, SQLSearch search, String newValue) {
        String columnName;
        switch (search) {
            case BANK_LEVEL -> columnName = "bank_level";
            case DEBT -> columnName = "debt";
            case INTEREST -> columnName = "interest";
            case MONEY -> columnName = "money";
            default -> {
                BPLogger.Console.warn("Invalid SQLSearch specified as parameter for query.");
                return;
            }
        }

        String insert = "INSERT INTO " + bankName + " (uuid, " + columnName + ") VALUES('" + player.getUniqueId()
                + "', '" + newValue + "')";
        String setQuery = columnName + "='" + newValue + "'";

        String query;
        if (ConfigValues.isMySqlEnabled())
            query = insert + " ON DUPLICATE KEY UPDATE " + setQuery;
        else
            query = insert + " ON CONFLICT(uuid) DO UPDATE SET " + setQuery;

        try (Connection connection = getConnection();
                PreparedStatement ps = connection.prepareStatement(query)) {
            ps.executeUpdate();
        } catch (SQLException e) {
            BPLogger.Console.error(e,
                    "Cannot set " + columnName + " for player " + player.getName() + " in bank " + bankName + ".");
        }
    }
}
