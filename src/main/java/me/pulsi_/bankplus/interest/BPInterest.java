package me.pulsi_.bankplus.interest;

import me.pulsi_.bankplus.BankPlus;
import me.pulsi_.bankplus.bankSystem.Bank;
import me.pulsi_.bankplus.bankSystem.BankUtils;
import me.pulsi_.bankplus.managers.BPTaskManager;
import me.pulsi_.bankplus.sql.BPSQL;
import me.pulsi_.bankplus.utils.BPLogger;
import me.pulsi_.bankplus.utils.BPUtils;
import me.pulsi_.bankplus.utils.SavesFile;
import me.pulsi_.bankplus.values.ConfigValues;
import org.bukkit.Bukkit;
import org.bukkit.OfflinePlayer;

import java.math.BigDecimal;
import java.util.List;

public class BPInterest {

    public static final String INTEREST_SAVE_PATH = "interest-save";
    private static final int OFFLINE_PAGE_SIZE = 1000;

    private long cooldown = 0;
    private boolean wasDisabled = true, isOfflineInterestEnabled;
    private final java.util.Map<String, java.util.Set<java.util.UUID>> onlineCense = new java.util.concurrent.ConcurrentHashMap<>();

    /**
     * Get the time left, in milliseconds, before the interest will be given.
     * 
     * @return Time left in milliseconds.
     */
    public long getInterestCooldownMillis() {
        return cooldown - System.currentTimeMillis();
    }

    /**
     * Restart the interest cooldown.
     *
     * @param loadFromFile Set to true if you want to restart the interest
     *                     cooldown to the one saved in the interest-save file.
     */
    public void restartInterest(boolean loadFromFile) {
        isOfflineInterestEnabled = ConfigValues.isOfflineInterestEnabled();

        long interestSave = 0;
        if (loadFromFile)
            interestSave = SavesFile.getLong(INTEREST_SAVE_PATH);

        if (interestSave > 0)
            cooldown = System.currentTimeMillis() + interestSave;
        else
            cooldown = System.currentTimeMillis() + ConfigValues.getInterestDelay();
        loopInterest();
    }

    public void giveInterest() {
        if (!ConfigValues.isMultiInstanceEnabled() || ConfigValues.isMultiInstanceMaster()) {
            if (ConfigValues.isMultiInstanceEnabled()) {
                if (!me.pulsi_.bankplus.sql.BPSQL.tryLockInterest())
                    return;
            }

            long newTime = System.currentTimeMillis() + ConfigValues.getInterestDelay();
            if (ConfigValues.isMultiInstanceEnabled()) {
                me.pulsi_.bankplus.sql.BPSQL.setNextInterestTime(newTime);
                cooldown = newTime;

                String tickId = java.util.UUID.randomUUID().toString();
                onlineCense.put(tickId, new java.util.concurrent.ConcurrentSkipListSet<>());

                for (org.bukkit.entity.Player p : Bukkit.getOnlinePlayers()) {
                    onlineCense.get(tickId).add(p.getUniqueId());
                }

                if (BankPlus.INSTANCE().getRedisManager() != null) {
                    BankPlus.INSTANCE().getRedisManager().publish("bankplus:interest",
                            ConfigValues.getMultiInstanceNode() + "|REQUEST_ONLINE|" + tickId);
                }

                Bukkit.getScheduler().runTaskLaterAsynchronously(BankPlus.INSTANCE(), () -> {
                    processMasterInterest(tickId, newTime);
                }, 40L);
            } else {
                cooldown = newTime;
                Bukkit.getScheduler().runTaskAsynchronously(BankPlus.INSTANCE(), () -> {
                    processInterestSingle(newTime);
                });
            }
        } else {
            long dbTime = me.pulsi_.bankplus.sql.BPSQL.getNextInterestTime();
            if (dbTime > System.currentTimeMillis()) {
                cooldown = dbTime;
            } else {
                cooldown = System.currentTimeMillis() + 10000;
            }
        }
    }

    private void processMasterInterest(String tickId, long newTime) {
        java.util.Set<java.util.UUID> globallyOnline = onlineCense.remove(tickId);
        if (globallyOnline == null)
            globallyOnline = new java.util.HashSet<>();

        if (isOfflineInterestEnabled) {
            processOfflineInterestSql(globallyOnline);
        }

        Bukkit.getScheduler().runTask(BankPlus.INSTANCE(), () -> executeClientInterestEmissions(newTime));
        if (BankPlus.INSTANCE().getRedisManager() != null) {
            BankPlus.INSTANCE().getRedisManager().publish("bankplus:interest_event",
                    ConfigValues.getMultiInstanceNode() + "|TICK|" + newTime);
        }
    }

    private void processInterestSingle(long newTime) {
        OnlineInterestMethod onlineMethod = new OnlineInterestMethod();
        Bukkit.getScheduler().runTask(BankPlus.INSTANCE(), () -> {
            for (org.bukkit.entity.Player player : Bukkit.getOnlinePlayers())
                onlineMethod.giveInterest(player);
        });
        if (isOfflineInterestEnabled)
            processOfflineInterestSql(java.util.Collections.emptySet());
    }

    public void executeClientInterestEmissions(long newTime) {
        cooldown = newTime;
        OnlineInterestMethod onlineMethod = new OnlineInterestMethod();
        for (org.bukkit.entity.Player p : Bukkit.getOnlinePlayers()) {
            onlineMethod.giveInterest(p);
            for (me.pulsi_.bankplus.economy.BPEconomy economy : me.pulsi_.bankplus.economy.BPEconomy.list()) {
                economy.invalidateLocalCache(p.getUniqueId());
            }
        }
    }

    public void replyOnlinePlayers(String tickId) {
        if (BankPlus.INSTANCE().getRedisManager() == null)
            return;
        StringBuilder uuids = new StringBuilder();
        for (org.bukkit.entity.Player p : Bukkit.getOnlinePlayers()) {
            uuids.append(p.getUniqueId().toString()).append(",");
        }
        String uuidStr = uuids.toString();
        if (uuidStr.endsWith(","))
            uuidStr = uuidStr.substring(0, uuidStr.length() - 1);

        BankPlus.INSTANCE().getRedisManager().publish("bankplus:interest_reply",
                ConfigValues.getMultiInstanceNode() + "|REPLY_ONLINE|" + tickId + "|" + uuidStr);
    }

    public void receiveOnlinePlayersReply(String tickId, String uuids) {
        java.util.Set<java.util.UUID> set = onlineCense.get(tickId);
        if (set != null && !uuids.isEmpty()) {
            for (String u : uuids.split(",")) {
                if (!u.isEmpty())
                    set.add(java.util.UUID.fromString(u));
            }
        }
    }

    private void processOfflineInterestSql(java.util.Set<java.util.UUID> globallyOnline) {
        OfflineInterestMethod offlineInterestMethod = new OfflineInterestMethod();
        long startedAt = System.currentTimeMillis();
        java.util.concurrent.atomic.AtomicInteger processed = new java.util.concurrent.atomic.AtomicInteger();
        java.util.concurrent.atomic.AtomicInteger pageCount = new java.util.concurrent.atomic.AtomicInteger();

        BPSQL.streamRegisteredUuids(ConfigValues.getMainGuiName(), OFFLINE_PAGE_SIZE, page -> {
            int pageProcessed = 0;
            for (java.util.UUID uuid : page) {
                if (globallyOnline.contains(uuid))
                    continue;

                try {
                    OfflinePlayer p = Bukkit.getOfflinePlayer(uuid);
                    if (p.isOnline())
                        continue;
                    offlineInterestMethod.giveInterest(p);
                    pageProcessed++;
                } catch (Throwable t) {
                    BPLogger.Console.warn("Failed to process offline interest for UUID " + uuid + ": " + t.getMessage());
                }
            }
            processed.addAndGet(pageProcessed);
            int pageNumber = pageCount.incrementAndGet();
            BPLogger.Console.info("Offline interest page #" + pageNumber + " processed " + pageProcessed + " players.");
        }, () -> {
            long elapsed = System.currentTimeMillis() - startedAt;
            BPLogger.Console.info("Offline interest completed. Processed " + processed.get() + " players in " + elapsed + "ms.");
        }, throwable -> BPLogger.Console.error(throwable, "Offline interest stream failed."));
    }

    /**
     * Save the current interest time left to the saves file.
     */
    public void saveInterest() {
        SavesFile.set(INTEREST_SAVE_PATH, getInterestCooldownMillis());
    }

    public boolean isInterestActive() {
        if (!ConfigValues.isInterestEnabled()) {
            BPTaskManager.removeTask(BPTaskManager.INTEREST_TASK);
            wasDisabled = true;
            return false;
        }
        wasDisabled = false;
        return true;
    }

    public boolean wasDisabled() {
        return wasDisabled;
    }

    private void loopInterest() {
        if (!isInterestActive())
            return;
        if (getInterestCooldownMillis() <= 0)
            giveInterest();
        BPTaskManager.setTask(BPTaskManager.INTEREST_TASK,
                Bukkit.getScheduler().runTaskLater(BankPlus.INSTANCE(), this::loopInterest, 10L));
    }

    public abstract static class InterestMethod {

        /**
         * Method to give the interest to the specified player.
         *
         * @param p The player, as default offline, but could be online, should be
         *          checked.
         */
        public abstract void giveInterest(OfflinePlayer p);

        /**
         * Calculate the amount of money that the player would receive with the current
         * interest rate.
         *
         * @param bank            The bank where to calculate the interest.
         * @param p               The player to retrieve bank level and other
         *                        information.
         * @param defaultInterest The interest rate as fallback.
         * @return The amount of money with all calculations (interest limiter) already
         *         made.
         */
        public static BigDecimal getInterestMoney(Bank bank, OfflinePlayer p, BigDecimal defaultInterest) {
            BigDecimal playerBalance = bank.getBankEconomy().getBankBalance(p);

            if (!ConfigValues.isInterestLimiterEnabled() || !ConfigValues.isAccumulatingInterestLimiter())
                return playerBalance.multiply(defaultInterest.divide(BigDecimal.valueOf(100)));

            List<String> limiter = BankUtils.getInterestLimiter(bank, BankUtils.getCurrentLevel(bank, p));
            BigDecimal result = BigDecimal.ZERO, count = playerBalance;

            for (String line : limiter) {
                if (!line.contains(":"))
                    continue;

                String[] split1 = line.split(":");
                if (BPUtils.isInvalidNumber(split1[1]))
                    continue;

                String[] split2 = split1[0].split("-");
                if (BPUtils.isInvalidNumber(split2[0]) || BPUtils.isInvalidNumber(split2[1]))
                    continue;

                String interest = split1[1].replace("%", ""), from = split2[0], to = split2[1];
                BigDecimal interestRate = new BigDecimal(interest), fromNumber = new BigDecimal(from),
                        toNumber = new BigDecimal(to);

                if (fromNumber.compareTo(toNumber) > 0)
                    toNumber = fromNumber;

                if (toNumber.compareTo(count) < 0) {
                    result = result.add(toNumber.multiply(interestRate).divide(BigDecimal.valueOf(100)));
                    count = count.subtract(toNumber);
                } else {
                    result = result.add(count.multiply(interestRate).divide(BigDecimal.valueOf(100)));
                    return result;
                }
            }
            return result;
        }

        /**
         * Check if the specified player is offline from more than the limit set in the
         * config file.
         *
         * @param p The player to check.
         * @return true if it's offline for more than the limit.
         */
        public static boolean offlineTimeExpired(OfflinePlayer p) {
            if (ConfigValues.getOfflineInterestLimit() <= 0L)
                return false;
            long lastSeen;
            try {
                lastSeen = p.getLastSeen();
            } catch (NoSuchMethodError e) {
                lastSeen = p.getLastPlayed();
            }
            return (System.currentTimeMillis() - lastSeen) > ConfigValues.getOfflineInterestLimit();
        }

    }
}
