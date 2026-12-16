package me.pulsi_.bankplus.economy;

import me.pulsi_.bankplus.BankPlus;
import me.pulsi_.bankplus.account.BPPlayer;
import me.pulsi_.bankplus.account.PlayerRegistry;
import me.pulsi_.bankplus.bankSystem.Bank;
import me.pulsi_.bankplus.bankSystem.BankRegistry;
import me.pulsi_.bankplus.bankSystem.BankUtils;
import me.pulsi_.bankplus.events.BPAfterTransactionEvent;
import me.pulsi_.bankplus.events.BPPreTransactionEvent;
import me.pulsi_.bankplus.listeners.playerChat.PlayerChatMethod;
import me.pulsi_.bankplus.sql.BPSQL;
import me.pulsi_.bankplus.utils.BPUtils;
import me.pulsi_.bankplus.utils.texts.BPFormatter;
import me.pulsi_.bankplus.utils.texts.BPMessages;
import me.pulsi_.bankplus.values.ConfigValues;
import me.pulsi_.bankplus.values.MessageValues;
import net.milkbowl.vault.economy.Economy;
import net.milkbowl.vault.economy.EconomyResponse;
import org.bukkit.Bukkit;
import org.bukkit.OfflinePlayer;
import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.scheduler.BukkitTask;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;

public class BPEconomy {

    private static final Map<UUID, VaultLedger> VAULT_LEDGERS = new ConcurrentHashMap<>();
    private static final Object VAULT_LOCK = new Object();
    private static final BigDecimal BALANCE_TOLERANCE = new BigDecimal("0.05");
    private static BukkitTask vaultReconcileTask;

    private final Bank originBank;
    private final Cache<UUID, Holder> holders = Caffeine.newBuilder()
            .expireAfterAccess(10, TimeUnit.MINUTES)
            .build();
    private final Set<UUID> operations = ConcurrentHashMap.newKeySet();

    public BPEconomy(Bank originBank) {
        this.originBank = originBank;
    }

    /**
     * Utility method to retrieve easier an economy by its name.
     *
     * @param bankName The name of the bank name where to get the economy.
     * @return The economy of the specified bank, or null if invalid.
     */
    public static BPEconomy get(String bankName) {
        Bank bank = BankRegistry.getBank(bankName);
        if (bank == null)
            return null;
        return bank.getBankEconomy();
    }

    /**
     * Utility method to retrieve easier all the registered economies.
     *
     * @return A list of economies or registered banks.
     */
    public static List<BPEconomy> list() {
        List<BPEconomy> economies = new ArrayList<>();
        for (Bank bank : BankRegistry.getBanks().values())
            economies.add(bank.getBankEconomy());
        return economies;
    }

    /**
     * Utility method to retrieve easier all the registered bank names.
     *
     * @return A set of registered bank names.
     */
    public static Set<String> nameList() {
        return BankRegistry.getBanks().keySet();
    }

    /**
     * Wallet balance that is safe to deposit.
     * <p>
     * While a Vault debit is still missing from getBalance(), this returns the
     * ledger balance instead of the stale reading. A repeating reconciler drops
     * that ledger once getBalance() catches up, so a restart is not required.
     */
    public static BigDecimal getEffectiveVaultBalance(Player p) {
        BigDecimal raw = rawVaultBalance(p);
        synchronized (VAULT_LOCK) {
            return spendableVaultBalance(p.getUniqueId(), raw);
        }
    }

    /**
     * Return a list with all player balances of all banks.
     * <p>
     * This is a heavy method, and it is preferable to call it asynchronously.
     *
     * @return A hashmap with the player name as KEY and the sum of all the player
     *         bank balances as VALUE.
     */
    public static LinkedHashMap<String, BigDecimal> getAllEconomiesBankBalances() {
        LinkedHashMap<String, BigDecimal> balances = new LinkedHashMap<>();
        for (OfflinePlayer p : Bukkit.getOfflinePlayers())
            balances.put(p.getName(), getBankBalancesSum(p));
        return balances;
    }

    /**
     * Get the sum of player bank balances of all banks.
     *
     * @param p The player.
     */
    public static BigDecimal getBankBalancesSum(OfflinePlayer p) {
        BigDecimal amount = BigDecimal.ZERO;
        for (BPEconomy economy : list()) {
            BigDecimal add;
            if (economy.isPlayerLoaded(p))
                add = economy.getBankBalance(p);
            else
                add = economy.getHolder(p).money;

            amount = amount.add(add);
        }
        return amount;
    }

    public Bank getOriginBank() {
        return originBank;
    }

    /**
     * Get a set of player uuids that are loaded to this economy.
     *
     * @return A set of uuids.
     */
    public Set<UUID> getLoadedPlayers() {
        return holders.asMap().keySet();
    }

    /**
     * Check if the specified player is loaded to this economy.
     * <p>
     * A loaded player will be able to do transactions, if a player hasn't
     * been loaded yet (for load cooldown, or MySQL waiting for response),
     * all his transactions will be denied to avoid dupe or other kind of problems.
     *
     * @param p The player to check.
     * @return true if the player has been loaded, false otherwise.
     */
    public boolean isPlayerLoaded(OfflinePlayer p) {
        return holders.getIfPresent(p.getUniqueId()) != null;
    }

    /**
     * Returns the holder instance of the specified player, this
     * method will load it completely and may take few moments.
     * <p>
     * If the player is already loaded, it will return the registered holder.
     *
     * @param p The player.
     * @return The holder of the specified player.
     */
    public Holder getHolder(OfflinePlayer p) {
        return getHolder(p, true);
    }

    /**
     * Returns the holder instance of the specified player, this
     * method will load it completely and may take few moments.
     * <p>
     * If the player is already loaded, it will return the registered holder.
     *
     * @param p             The player.
     * @param wasRegistered If false, the money in the main bank will be set as
     *                      first join amount.
     * @return The holder of the specified player.
     */
    public Holder getHolder(OfflinePlayer p, boolean wasRegistered) {
        Holder holder = holders.getIfPresent(p.getUniqueId());
        if (holder != null)
            return holder;

        boolean useStartAmount = !wasRegistered && BankUtils.isMainBank(originBank);
        holder = new Holder();

        String bankName = originBank.getIdentifier();

        holder.bankLevel = Math.max(1, BPSQL.getBankLevel(p, bankName));
        holder.debt = BPSQL.getDebt(p, bankName);
        holder.money = useStartAmount ? ConfigValues.getStartAmount() : BPSQL.getMoney(p, bankName);

        holders.put(p.getUniqueId(), holder);
        return holder;
    }

    /**
     * Sincroniza o Holder local puxando as variáveis mais recentes diretamente do
     * banco.
     * Somente funciona quando as credenciais e features de SQL/multi-instância
     * estão ativados e
     * caso o player esteja devidamente cacheado e online.
     *
     * @param p The offline player.
     */
    public void syncHolder(OfflinePlayer p) {
        String bankName = originBank.getIdentifier();
        Holder holder = holders.getIfPresent(p.getUniqueId());
        if (holder == null)
            holder = new Holder();

        holder.money = BPSQL.getMoney(p, bankName);
        holder.debt = BPSQL.getDebt(p, bankName);
        holder.bankLevel = Math.max(1, BPSQL.getBankLevel(p, bankName));
        holders.put(p.getUniqueId(), holder);
    }

    /**
     * Load the player information, cache it and mark the player as loaded.
     * <p>
     * It is advised to execute this method asynchronously if
     * loading from MySQL or other processes that requires time.
     *
     * @param p The player to load.
     *          return only a copy of the holder to read values.
     * @return The holder created.
     */
    public Holder loadPlayer(OfflinePlayer p) {
        return loadPlayer(p, true);
    }

    /**
     * Load the player information, cache it and mark the player as loaded.
     * <p>
     * It is advised to execute this method asynchronously if
     * loading from MySQL or other processes that requires time.
     *
     * @param p             The player to load.
     * @param wasRegistered If false, the money in the main bank will be set as
     *                      first join amount.
     *                      return only a copy of the holder to read values.
     * @return The holder created.
     */
    public Holder loadPlayer(OfflinePlayer p, boolean wasRegistered) {
        return getHolder(p, wasRegistered);
    }

    /**
     * Unload the player from this economy, deleting the cached holder.
     *
     * @param p The player.
     * @return The holder that has been removed.
     */
    public Holder unloadPlayer(OfflinePlayer p) {
        Holder h = holders.getIfPresent(p.getUniqueId());
        holders.invalidate(p.getUniqueId());
        return h != null ? h : new Holder();
    }

    /**
     * Get the player bank balance of the selected bank.
     * <p>
     * If the player hasn't been loaded or is offline, you should use getHolder to
     * retrieve information.
     *
     * @param p The player.
     */
    public BigDecimal getBankBalance(OfflinePlayer p) {
        // Using #getHolder fixes the problem with offline values, loading them if not
        // present in the hashmap, or getting the already registered for better
        // performance.
        return getHolder(p).money;
    }

    /**
     * Set the player's money to the specified amount.
     * <p>
     * ! IMPORTANT !
     * Do not use methods to manage player balance in
     * BPTransactionListeners without ignoring the events,
     * it will cause an infinite loop and crash the server.
     * <p>
     * To fix that, use the method #(OfflinePlayer, BigDecimal,
     * Boolean(ignoreEvents))
     *
     * @return Number representing the actual amount set.
     */
    public CompletableFuture<BigDecimal> setBankBalance(OfflinePlayer p, BigDecimal amount) {
        return setBankBalance(p, amount, TransactionType.SET);
    }

    /**
     * Set the player's money to the specified amount.
     *
     * @param ignoreEvents Choose if ignoring or not the bankplus transaction event.
     * @return Number representing the actual amount set.
     */
    public CompletableFuture<BigDecimal> setBankBalance(OfflinePlayer p, BigDecimal amount, boolean ignoreEvents) {
        return setBankBalance(p, amount, ignoreEvents, TransactionType.SET);
    }

    /**
     * Set the player's money to the specified amount.
     * <p>
     * ! IMPORTANT !
     * Do not use methods to manage player balance in
     * BPTransactionListeners without ignoring the events,
     * it will cause an infinite loop and crash the server.
     * <p>
     * To fix that, use the method #(OfflinePlayer, BigDecimal,
     * Boolean(ignoreEvents))
     *
     * @param type Override the transaction type with the one you choose.
     * @return Number representing the actual amount set.
     */
    public CompletableFuture<BigDecimal> setBankBalance(OfflinePlayer p, BigDecimal amount, TransactionType type) {
        return setBankBalance(p, amount, false, type);
    }

    private CompletableFuture<BigDecimal> setBankBalance(OfflinePlayer p, BigDecimal amount, boolean ignoreEvents,
            TransactionType type) {
        return runSync(() -> {
            if (!startAndCheckOperationAllowed(p))
                return CompletableFuture.completedFuture(BigDecimal.ZERO);

            BigDecimal target = amount;
            if (!ignoreEvents) {
                BPPreTransactionEvent event = preTransactionEvent(p, type, target);
                if (event.isCancelled()) {
                    endOperation(p);
                    return CompletableFuture.completedFuture(BigDecimal.ZERO);
                }
                target = event.getTransactionAmount();
            }

            BigDecimal capacity = BankUtils.getCapacity(originBank, p);
            if (capacity.compareTo(BigDecimal.ZERO) > 0)
                target = target.min(capacity);

            BigDecimal result = BigDecimal.ZERO.max(target);
            return setMoney(p, result, ignoreEvents, type, result);
        }).thenCompose(future -> future);
    }

    /**
     * Add to the player's money the specified amount.
     * <p>
     * ! IMPORTANT !
     * Do not use methods to manage player balance in
     * BPTransactionListeners without ignoring the events,
     * it will cause an infinite loop and crash the server.
     * <p>
     * To fix that, use the method #(OfflinePlayer, BigDecimal,
     * Boolean(ignoreEvents))
     *
     * @return Number representing the actual amount added.
     */
    public CompletableFuture<BigDecimal> addBankBalance(OfflinePlayer p, BigDecimal amount) {
        return addBankBalance(p, amount, false, TransactionType.ADD);
    }

    /**
     * Add to the player's money the specified amount.
     *
     * @param ignoreEvents Choose if ignoring or not the bankplus transaction event.
     * @return Number representing the actual amount added.
     */
    public CompletableFuture<BigDecimal> addBankBalance(OfflinePlayer p, BigDecimal amount, boolean ignoreEvents) {
        return addBankBalance(p, amount, ignoreEvents, TransactionType.ADD);
    }

    /**
     * Add to the player's money the specified amount.
     * <p>
     * ! IMPORTANT !
     * Do not use methods to manage player balance in
     * BPTransactionListeners without ignoring the events,
     * it will cause an infinite loop and crash the server.
     * <p>
     * To fix that, use the method #(OfflinePlayer, BigDecimal,
     * Boolean(ignoreEvents))
     *
     * @param type Override the transaction type with the one you choose.
     * @return Number representing the actual amount added.
     */
    public CompletableFuture<BigDecimal> addBankBalance(OfflinePlayer p, BigDecimal amount, TransactionType type) {
        return addBankBalance(p, amount, false, type);
    }

    private CompletableFuture<BigDecimal> addBankBalance(OfflinePlayer p, BigDecimal amount, boolean ignoreEvents,
            TransactionType type) {
        return addBankBalance(p, amount, ignoreEvents, type, false);
    }

    private CompletableFuture<BigDecimal> addBankBalance(OfflinePlayer p, BigDecimal amount, boolean ignoreEvents,
            TransactionType type, boolean skipOperationCheck) {
        return runSync(() -> {
            if (!skipOperationCheck && !startAndCheckOperationAllowed(p))
                return CompletableFuture.completedFuture(BigDecimal.ZERO);

            BigDecimal target = amount;
            if (!ignoreEvents) {
                BPPreTransactionEvent event = preTransactionEvent(p, type, target);
                if (event.isCancelled()) {
                    endOperation(p);
                    return CompletableFuture.completedFuture(BigDecimal.ZERO);
                }
                target = event.getTransactionAmount();
            }

            BigDecimal capacity = BankUtils.getCapacity(originBank, p);
            BigDecimal balance = getBankBalance(p);
            BigDecimal result;
            if (capacity.compareTo(BigDecimal.ZERO) <= 0)
                result = target;
            else if (balance.add(target).compareTo(capacity) < 0)
                result = target;
            else
                result = capacity.subtract(balance).max(BigDecimal.ZERO);

            return addMoneyAtomic(p, result, ignoreEvents, type);
        }).thenCompose(future -> future);
    }

    /**
     * Remove from the player's money the specified amount.
     * <p>
     * ! IMPORTANT !
     * Do not use methods to manage player balance in
     * BPTransactionListeners without ignoring the events,
     * it will cause an infinite loop and crash the server.
     * <p>
     * To fix that, use the method #(OfflinePlayer, BigDecimal,
     * Boolean(ignoreEvents))
     *
     * @return Number representing the actual amount removed.
     */
    public CompletableFuture<BigDecimal> removeBankBalance(OfflinePlayer p, BigDecimal amount) {
        return removeBankBalance(p, amount, false, TransactionType.REMOVE);
    }

    /**
     * Remove from the player's money the specified amount.
     *
     * @param ignoreEvents Choose if ignoring or not the bankplus transaction event.
     * @return Number representing the actual amount removed.
     */
    public CompletableFuture<BigDecimal> removeBankBalance(OfflinePlayer p, BigDecimal amount, boolean ignoreEvents) {
        return removeBankBalance(p, amount, ignoreEvents, TransactionType.REMOVE);
    }

    /**
     * Remove from the player's money the specified amount.
     * <p>
     * ! IMPORTANT !
     * Do not use methods to manage player balance in
     * BPTransactionListeners without ignoring the events,
     * it will cause an infinite loop and crash the server.
     * <p>
     * To fix that, use the method #(OfflinePlayer, BigDecimal,
     * Boolean(ignoreEvents))
     *
     * @param type Override the transaction type with the one you choose.
     * @return Number representing the actual amount removed.
     */
    public CompletableFuture<BigDecimal> removeBankBalance(OfflinePlayer p, BigDecimal amount, TransactionType type) {
        return removeBankBalance(p, amount, false, type);
    }

    private CompletableFuture<BigDecimal> removeBankBalance(OfflinePlayer p, BigDecimal amount, boolean ignoreEvents,
            TransactionType type) {
        return removeBankBalance(p, amount, ignoreEvents, type, false);
    }

    private CompletableFuture<BigDecimal> removeBankBalance(OfflinePlayer p, BigDecimal amount, boolean ignoreEvents,
            TransactionType type, boolean skipOperationCheck) {
        return runSync(() -> {
            if (!skipOperationCheck && !startAndCheckOperationAllowed(p))
                return CompletableFuture.completedFuture(BigDecimal.ZERO);

            BigDecimal target = amount;
            if (!ignoreEvents) {
                BPPreTransactionEvent event = preTransactionEvent(p, type, target);
                if (event.isCancelled()) {
                    endOperation(p);
                    return CompletableFuture.completedFuture(BigDecimal.ZERO);
                }
                target = event.getTransactionAmount();
            }

            BigDecimal balance = getBankBalance(p);
            BigDecimal result = balance.subtract(target).compareTo(BigDecimal.ZERO) < 0 ? balance : target;
            return removeMoneyAtomic(p, result, ignoreEvents, type);
        }).thenCompose(future -> future);
    }

    /**
     * Get the player debt.
     *
     * @param p The player.
     */
    public BigDecimal getDebt(OfflinePlayer p) {
        return getHolder(p).debt;
    }

    /**
     * Set the player debt to the specified amount.
     *
     * @param p      The player.
     * @param amount The new debt amount.
     */
    public CompletableFuture<BigDecimal> setDebt(OfflinePlayer p, BigDecimal amount) {
        return runSync(() -> {
            if (!startAndCheckOperationAllowed(p))
                return CompletableFuture.completedFuture(BigDecimal.ZERO);

            BigDecimal newDebt = amount.max(BigDecimal.ZERO);
            return runAsync(() -> BPSQL.atomicSetDebt(p, originBank.getIdentifier(), newDebt))
                    .thenCompose(updated -> runSync(() -> {
                        loadPlayer(p).setDebt(updated);
                        endOperation(p);
                        return updated;
                    })).whenComplete((ignored, throwable) -> {
                        if (throwable != null)
                            runSync(() -> {
                                endOperation(p);
                                return null;
                            });
                    });
        }).thenCompose(future -> future);
    }

    /**
     * Get the current bank level.
     *
     * @param p The player.
     * @return The current bank level.
     */
    public int getBankLevel(OfflinePlayer p) {
        return getHolder(p).bankLevel;
    }

    /**
     * Set the player's bank to the specified level.
     *
     * @param p     The player.
     * @param level The new level to set.
     */
    public CompletableFuture<Integer> setBankLevel(OfflinePlayer p, int level) {
        return runSync(() -> {
            if (!startAndCheckOperationAllowed(p))
                return CompletableFuture.completedFuture(1);

            int newLevel = Math.max(1, level);
            return runAsync(() -> BPSQL.atomicSetBankLevel(p, originBank.getIdentifier(), newLevel))
                    .thenCompose(updated -> runSync(() -> {
                        loadPlayer(p).setBankLevel(updated);
                        broadcastInvalidate(p);
                        endOperation(p);
                        return updated;
                    })).whenComplete((ignored, throwable) -> {
                        if (throwable != null)
                            runSync(() -> {
                                endOperation(p);
                                return null;
                            });
                    });
        }).thenCompose(future -> future);
    }

    /**
     * Method internally used to simplify the transactions, automatically end
     * operations.
     */
    private CompletableFuture<BigDecimal> setMoney(OfflinePlayer p, BigDecimal amount, boolean ignoreEvents,
            TransactionType type, BigDecimal transactionAmount) {
        return runAsync(() -> BPSQL.atomicSetBalance(p, originBank.getIdentifier(), amount))
                .thenCompose(updated -> runSync(() -> {
                    loadPlayer(p).setMoney(updated);
                    broadcastInvalidate(p);
                    if (!ignoreEvents)
                        afterTransactionEvent(p, type, transactionAmount);
                    endOperation(p);
                    return updated;
                })).whenComplete((ignored, throwable) -> {
                    if (throwable != null)
                        runSync(() -> {
                            endOperation(p);
                            return null;
                        });
                });
    }

    private CompletableFuture<BigDecimal> addMoneyAtomic(OfflinePlayer p, BigDecimal amount, boolean ignoreEvents,
            TransactionType type) {
        return runAsync(() -> BPSQL.atomicModifyBalance(p, originBank.getIdentifier(), amount, true))
                .thenCompose(updated -> runSync(() -> {
                    loadPlayer(p).setMoney(updated);
                    broadcastInvalidate(p);
                    if (!ignoreEvents)
                        afterTransactionEvent(p, type, amount);
                    endOperation(p);
                    return amount;
                })).whenComplete((ignored, throwable) -> {
                    if (throwable != null)
                        runSync(() -> {
                            endOperation(p);
                            return null;
                        });
                });
    }

    private CompletableFuture<BigDecimal> removeMoneyAtomic(OfflinePlayer p, BigDecimal amount, boolean ignoreEvents,
            TransactionType type) {
        return runAsync(() -> BPSQL.atomicModifyBalance(p, originBank.getIdentifier(), amount, false))
                .thenCompose(updated -> runSync(() -> {
                    loadPlayer(p).setMoney(updated);
                    broadcastInvalidate(p);
                    if (!ignoreEvents)
                        afterTransactionEvent(p, type, amount);
                    endOperation(p);
                    return amount;
                })).whenComplete((ignored, throwable) -> {
                    if (throwable != null)
                        runSync(() -> {
                            endOperation(p);
                            return null;
                        });
                });
    }

    public void invalidateLocalCache(java.util.UUID uuid) {
        holders.invalidate(uuid);
        Player player = Bukkit.getPlayer(uuid);
        if (player != null && player.isOnline()) {
            Bukkit.getScheduler().runTaskAsynchronously(BankPlus.INSTANCE(), () -> syncHolder(player));
        }
    }

    private void broadcastInvalidate(OfflinePlayer p) {
        if (ConfigValues.isMultiInstanceEnabled() && BankPlus.INSTANCE().getRedisManager() != null) {
            BankPlus.INSTANCE().getRedisManager().publish("bankplus:balance_update",
                    ConfigValues.getMultiInstanceNode() + "|" + originBank.getIdentifier() + "|"
                            + p.getUniqueId().toString());
        }
    }

    /**
     * Shortcut for the deposit method of BankPlus.
     *
     * @param p      The player depositing.
     * @param amount The amount to deposit.
     */
    public CompletableFuture<BigDecimal> deposit(Player p, BigDecimal amount) {
        return runSync(() -> {
            if (!startAndCheckOperationAllowed(p))
                return CompletableFuture.completedFuture(BigDecimal.ZERO);

            if (BPUtils.isBankFull(p, originBank)) {
                endOperation(p);
                return CompletableFuture.completedFuture(BigDecimal.ZERO);
            }

            BPPreTransactionEvent event = preTransactionEvent(p, TransactionType.DEPOSIT, amount);
            if (event.isCancelled()) {
                endOperation(p);
                return CompletableFuture.completedFuture(BigDecimal.ZERO);
            }

            BigDecimal txAmount = event.getTransactionAmount();
            if (minimumAmount(p, txAmount, ConfigValues.getDepositMinimumAmount())) {
                endOperation(p);
                return CompletableFuture.completedFuture(BigDecimal.ZERO);
            }

            Economy economy = BankPlus.INSTANCE().getVaultEconomy();
            BigDecimal wallet = getEffectiveVaultBalance(p);
            if (hasUnconfirmedVaultDebit(p.getUniqueId())
                    && wallet.compareTo(BigDecimal.ZERO) == 0) {
                endOperation(p);
                return CompletableFuture.completedFuture(BigDecimal.ZERO);
            }
            if (!BPUtils.checkPreRequisites(wallet, txAmount, p)) {
                endOperation(p);
                return CompletableFuture.completedFuture(BigDecimal.ZERO);
            }

            if (wallet.compareTo(txAmount) < 0)
                txAmount = wallet;

            BigDecimal maxDeposit = ConfigValues.getMaxDepositAmount();
            if (maxDeposit.compareTo(BigDecimal.ZERO) > 0 && txAmount.compareTo(maxDeposit) >= 0)
                txAmount = maxDeposit;

            BigDecimal capacity = BankUtils.getCapacity(originBank, p).subtract(getBankBalance(p));
            BigDecimal finalAmount = txAmount.min(capacity);

            BigDecimal depositTaxes = ConfigValues.getDepositTaxes();
            BigDecimal taxes = BigDecimal.ZERO;
            if (depositTaxes.compareTo(BigDecimal.ZERO) > 0 && !p.hasPermission("bankplus.deposit.bypass-taxes")) {
                if (txAmount.compareTo(capacity) <= 0) {
                    taxes = finalAmount.multiply(depositTaxes.divide(BigDecimal.valueOf(100)));
                } else {
                    taxes = capacity.multiply(depositTaxes).divide(BigDecimal.valueOf(100), RoundingMode.DOWN);
                    taxes = taxes.min(finalAmount).max(BigDecimal.ZERO);
                    finalAmount = finalAmount.add(taxes);
                }
            }

            BigDecimal actualDepositingMoney = finalAmount.subtract(taxes);
            if (finalAmount.compareTo(BigDecimal.ZERO) <= 0 || actualDepositingMoney.compareTo(BigDecimal.ZERO) <= 0) {
                endOperation(p);
                return CompletableFuture.completedFuture(BigDecimal.ZERO);
            }

            BigDecimal rawBefore = rawVaultBalance(p);
            EconomyResponse depositResponse;
            try {
                depositResponse = economy.withdrawPlayer(p, finalAmount.doubleValue());
            } catch (RuntimeException exception) {
                endOperation(p);
                throw exception;
            }
            if (BPUtils.hasFailed(p, depositResponse)) {
                endOperation(p);
                return CompletableFuture.completedFuture(BigDecimal.ZERO);
            }
            // Reserve stays until getBalance() or the Vault response shows the debit.
            // Clearing it when the bank row is saved is what allowed the next click
            // to deposit the same coins again.
            noteVaultDebit(p, rawBefore, finalAmount, depositResponse);

            BigDecimal eventAmount = txAmount;
            BigDecimal finalTaxes = taxes;
            return addBankBalance(p, actualDepositingMoney, true, TransactionType.ADD, true)
                    .thenCompose(added -> runSync(() -> {
                        List<String> replacers = BPUtils.placeValues(p, added);
                        replacers.addAll(BPUtils.placeValues(finalTaxes, "taxes"));
                        BPMessages.sendIdentifier(p, "Success-Deposit", replacers);

                        if (ConfigValues.isDepositSoundEnabled())
                            BPUtils.playSound(ConfigValues.getDepositSound(), p);

                        afterTransactionEvent(p, TransactionType.DEPOSIT, eventAmount);
                        return added;
                    }));
        }).thenCompose(future -> future);
    }

    /**
     * Shortcut for the withdraw method of BankPlus.
     *
     * @param p      The player withdrawing.
     * @param amount The amount to withdraw.
     */
    public CompletableFuture<BigDecimal> withdraw(Player p, BigDecimal amount) {
        return runSync(() -> {
            if (!startAndCheckOperationAllowed(p))
                return CompletableFuture.completedFuture(BigDecimal.ZERO);

            BPPreTransactionEvent event = preTransactionEvent(p, TransactionType.WITHDRAW, amount);
            if (event.isCancelled()) {
                endOperation(p);
                return CompletableFuture.completedFuture(BigDecimal.ZERO);
            }

            BigDecimal txAmount = event.getTransactionAmount();
            if (minimumAmount(p, txAmount, ConfigValues.getWithdrawMinimumAmount())) {
                endOperation(p);
                return CompletableFuture.completedFuture(BigDecimal.ZERO);
            }

            BigDecimal bankBal = getBankBalance(p);
            if (!BPUtils.checkPreRequisites(bankBal, txAmount, p)) {
                endOperation(p);
                return CompletableFuture.completedFuture(BigDecimal.ZERO);
            }

            BigDecimal maxWithdraw = ConfigValues.getMaxWithdrawAmount();
            if (maxWithdraw.compareTo(BigDecimal.ZERO) > 0 && txAmount.compareTo(maxWithdraw) >= 0)
                txAmount = maxWithdraw;
            if (bankBal.compareTo(txAmount) < 0)
                txAmount = bankBal;

            BigDecimal withdrawTaxes = ConfigValues.getWithdrawTaxes();
            BigDecimal taxes = BigDecimal.ZERO;
            if (withdrawTaxes.compareTo(BigDecimal.ZERO) > 0 && !p.hasPermission("bankplus.withdraw.bypass-taxes")) {
                taxes = txAmount.multiply(withdrawTaxes).divide(BigDecimal.valueOf(100), RoundingMode.DOWN);
                taxes = taxes.min(txAmount).max(BigDecimal.ZERO);
            }

            Economy economy = BankPlus.INSTANCE().getVaultEconomy();
            BigDecimal rawBefore = rawVaultBalance(p);
            BigDecimal creditedAmount = txAmount.subtract(taxes);
            EconomyResponse withdrawResponse = economy
                    .depositPlayer(p, creditedAmount.doubleValue());
            if (BPUtils.hasFailed(p, withdrawResponse)) {
                endOperation(p);
                return CompletableFuture.completedFuture(BigDecimal.ZERO);
            }
            noteVaultCredit(p, rawBefore, creditedAmount, withdrawResponse);

            BigDecimal eventAmount = txAmount;
            BigDecimal finalTaxes = taxes;
            return removeBankBalance(p, txAmount, true, TransactionType.REMOVE, true)
                    .thenCompose(removed -> runSync(() -> {
                        List<String> replacers = BPUtils.placeValues(p, removed.subtract(finalTaxes));
                        replacers.addAll(BPUtils.placeValues(finalTaxes, "taxes"));
                        BPMessages.sendIdentifier(p, "Success-Withdraw", replacers);

                        if (ConfigValues.isWithdrawSoundEnabled())
                            BPUtils.playSound(ConfigValues.getWithdrawSound(), p);

                        afterTransactionEvent(p, TransactionType.WITHDRAW, eventAmount);
                        return removed;
                    }));
        }).thenCompose(future -> future);
    }

    /**
     * Initialize the custom withdraw task for the selected player (Withdraw through
     * chat).
     *
     * @param p The player.
     */
    public void customDeposit(Player p) {
        if (MessageValues.isTitleCustomAmountEnabled())
            BPUtils.sendTitle(MessageValues.getCustomDepositTitle(), p);

        BPMessages.sendIdentifier(p, "Chat-Deposit");
        p.closeInventory();

        BPPlayer bpPlayer = PlayerRegistry.get(p);
        Bank bank = getOriginBank();
        bpPlayer.setOpenedBank(bank);
        bpPlayer.setDepositing(true);

        bpPlayer.setClosingTask(Bukkit.getScheduler().runTaskLater(BankPlus.INSTANCE(), () -> {
            PlayerChatMethod.reopenBank(bpPlayer, bank.getBankGui());
            BPMessages.sendIdentifier(p, "Chat-Time-Expired");
        }, ConfigValues.getChatExitTime() * 20L));
    }

    /**
     * Initialize the custom deposit task for the selected player (Deposit through
     * chat).
     *
     * @param p The player.
     */
    public void customWithdraw(Player p) {
        if (MessageValues.isTitleCustomAmountEnabled())
            BPUtils.sendTitle(MessageValues.getCustomWithdrawTitle(), p);

        BPMessages.sendIdentifier(p, "Chat-Withdraw");
        p.closeInventory();

        BPPlayer bpPlayer = PlayerRegistry.get(p);
        Bank bank = getOriginBank();
        bpPlayer.setOpenedBank(bank);
        bpPlayer.setWithdrawing(true);

        bpPlayer.setClosingTask(Bukkit.getScheduler().runTaskLater(BankPlus.INSTANCE(), () -> {
            PlayerChatMethod.reopenBank(bpPlayer, bank.getBankGui());
            BPMessages.sendIdentifier(p, "Chat-Time-Expired");
        }, ConfigValues.getChatExitTime() * 20L));
    }

    /**
     * Method used to execute the pay transaction.
     *
     * @param from   The player that will give the money.
     * @param to     The player that will receive your money.
     * @param amount How much money you want to pay.
     * @param toBank The bank where the money will be added.
     */
    public CompletableFuture<Void> pay(Player from, Player to, BigDecimal amount, Bank toBank) {
        return runSync(() -> {
            BigDecimal senderBalance = getBankBalance(from);
            if (senderBalance.compareTo(amount) < 0) {
                BPMessages.sendIdentifier(from, "Insufficient-Money");
                return CompletableFuture.<Void>completedFuture(null);
            }

            BPEconomy toEconomy = toBank.getBankEconomy();
            if (toEconomy.getBankBalance(to).compareTo(BankUtils.getCapacity(toBank, to)) >= 0) {
                BPMessages.sendIdentifier(from, "Bank-Full", "%player%$" + to.getName());
                return CompletableFuture.<Void>completedFuture(null);
            }

            return toEconomy.addBankBalance(to, amount, TransactionType.PAY)
                    .thenCompose(added -> runSync(() -> {
                        BigDecimal extra = amount.subtract(added);
                        BPMessages.sendIdentifier(to, "Payment-Received", BPUtils.placeValues(from, added));
                        return removeBankBalance(from, amount.subtract(extra), TransactionType.PAY)
                                .thenCompose(removed -> runSync(() -> {
                                    BPMessages.sendIdentifier(from, "Payment-Sent", BPUtils.placeValues(to, removed));
                                    return (Void) null;
                                }));
                    })).thenCompose(future -> future);
        }).thenCompose(future -> future);
    }

    private boolean minimumAmount(Player p, BigDecimal amount, BigDecimal minimum) {
        if (amount.compareTo(minimum) < 0) {
            BPMessages.sendIdentifier(p, "Minimum-Number", "%min%$" + minimum);
            return true;
        }
        return false;
    }

    private BPPreTransactionEvent preTransactionEvent(OfflinePlayer p, TransactionType type, BigDecimal amount) {
        BPPreTransactionEvent event = new BPPreTransactionEvent(
                p, type, getBankBalance(p), BankPlus.INSTANCE().getVaultEconomy().getBalance(p), amount,
                originBank.getIdentifier());
        Bukkit.getPluginManager().callEvent(event);
        return event;
    }

    private void afterTransactionEvent(OfflinePlayer p, TransactionType type, BigDecimal amount) {
        BPAfterTransactionEvent event = new BPAfterTransactionEvent(
                p, type, getBankBalance(p), BankPlus.INSTANCE().getVaultEconomy().getBalance(p), amount,
                originBank.getIdentifier());
        Bukkit.getPluginManager().callEvent(event);
    }

    /**
     * Check if the specified player is allowed to perform any type of operation.
     * <p>
     * This method will deny operations in case the player is online but
     * not yet loaded, or when he is already performing another operation.
     * <p>
     * This method, once called, will also automatically set the player
     * in an operating state if all the other check passes.
     *
     * @param p The player to check.
     * @return true if the transaction is allowed, false otherwise.
     */
    private boolean startAndCheckOperationAllowed(OfflinePlayer p) {
        if (p.isOnline() && !isPlayerLoaded(p))
            return false;

        return operations.add(p.getUniqueId());
    }

    /**
     * Remove the specified player from the operating state.
     *
     * @param p The player.
     */
    private void endOperation(OfflinePlayer p) {
        operations.remove(p.getUniqueId());
    }

    private static BigDecimal rawVaultBalance(Player p) {
        return BigDecimal.valueOf(BankPlus.INSTANCE().getVaultEconomy().getBalance(p));
    }

    /**
     * Caller must hold {@link #VAULT_LOCK}. Drops the ledger when {@code raw}
     * reaches the balance the last Vault call actually produced.
     *
     * @return true when the ledger was removed and {@code raw} is authoritative
     */
    private static boolean absorbVaultReading(UUID uuid, VaultLedger ledger, BigDecimal raw) {
        if (near(raw, ledger.expected) && !near(raw, ledger.staleRaw)) {
            releaseLedger(uuid, ledger, raw);
            return !VAULT_LEDGERS.containsKey(uuid);
        }
        if (raw.compareTo(ledger.staleRaw) < 0 && !near(raw, ledger.staleRaw)) {
            if (raw.compareTo(ledger.expected) <= 0 || near(raw, ledger.expected)) {
                releaseLedger(uuid, ledger, raw);
                return !VAULT_LEDGERS.containsKey(uuid);
            }
            ledger.staleRaw = raw;
            return false;
        }
        if (raw.compareTo(ledger.staleRaw) > 0 && !near(raw, ledger.staleRaw)) {
            ledger.expected = ledger.expected.add(raw.subtract(ledger.staleRaw)).max(BigDecimal.ZERO);
            ledger.staleRaw = raw;
            if (near(ledger.expected, raw)) {
                VAULT_LEDGERS.remove(uuid, ledger);
                return true;
            }
        }
        return false;
    }

    private static BigDecimal spendableVaultBalance(UUID uuid, BigDecimal raw) {
        VaultLedger ledger = VAULT_LEDGERS.get(uuid);
        if (ledger == null)
            return raw.max(BigDecimal.ZERO);
        if (absorbVaultReading(uuid, ledger, raw))
            return raw.max(BigDecimal.ZERO);
        ledger = VAULT_LEDGERS.get(uuid);
        if (ledger == null)
            return raw.max(BigDecimal.ZERO);
        return ledger.expected.max(BigDecimal.ZERO);
    }

    private static boolean hasUnconfirmedVaultDebit(UUID uuid) {
        synchronized (VAULT_LOCK) {
            VaultLedger ledger = VAULT_LEDGERS.get(uuid);
            return ledger != null && ledger.expected.compareTo(ledger.staleRaw) < 0;
        }
    }

    private static void noteVaultDebit(Player p, BigDecimal rawBefore, BigDecimal amount, EconomyResponse response) {
        if (amount.compareTo(BigDecimal.ZERO) <= 0)
            return;

        BigDecimal reported = BigDecimal.valueOf(response.balance);
        BigDecimal rawAfter = rawVaultBalance(p);
        BigDecimal debit = amount.negate();
        boolean keep;
        synchronized (VAULT_LOCK) {
            UUID uuid = p.getUniqueId();
            VaultLedger ledger = VAULT_LEDGERS.computeIfAbsent(uuid, ignored -> new VaultLedger(rawBefore));
            BigDecimal base = ledger.expected;
            if (usableReading(reported, ledger.staleRaw, rawBefore, debit)
                    || usableReading(reported, ledger.staleRaw, base, debit)) {
                ledger.expected = reported.max(BigDecimal.ZERO);
                if (near(rawAfter, ledger.expected))
                    releaseLedger(uuid, ledger, rawAfter);
                else
                    ledger.staleRaw = rawAfter;
            } else if (usableReading(rawAfter, ledger.staleRaw, rawBefore, debit)
                    || usableReading(rawAfter, ledger.staleRaw, base, debit)) {
                ledger.expected = rawAfter.max(BigDecimal.ZERO);
                releaseLedger(uuid, ledger, rawAfter);
            } else {
                ledger.expected = base.subtract(amount).max(BigDecimal.ZERO);
                ledger.staleRaw = rawAfter;
            }
            keep = VAULT_LEDGERS.containsKey(uuid);
        }
        if (keep)
            ensureVaultReconciler();
    }

    private static void noteVaultCredit(Player p, BigDecimal rawBefore, BigDecimal amount, EconomyResponse response) {
        if (amount.compareTo(BigDecimal.ZERO) <= 0)
            return;

        BigDecimal reported = BigDecimal.valueOf(response.balance);
        BigDecimal rawAfter = rawVaultBalance(p);
        boolean keep = false;
        synchronized (VAULT_LOCK) {
            UUID uuid = p.getUniqueId();
            VaultLedger ledger = VAULT_LEDGERS.get(uuid);
            if (ledger == null)
                return;

            if (usableReading(reported, ledger.staleRaw, ledger.expected, amount)
                    || usableReading(reported, ledger.staleRaw, rawBefore, amount)) {
                ledger.expected = reported.max(BigDecimal.ZERO);
                if (near(rawAfter, ledger.expected))
                    releaseLedger(uuid, ledger, rawAfter);
                else
                    ledger.staleRaw = rawAfter;
            } else if (usableReading(rawAfter, ledger.staleRaw, ledger.expected, amount)
                    || usableReading(rawAfter, ledger.staleRaw, rawBefore, amount)) {
                ledger.expected = rawAfter.max(BigDecimal.ZERO);
                releaseLedger(uuid, ledger, rawAfter);
            } else if (ledger.expected.compareTo(ledger.staleRaw) < 0) {
                ledger.pendingCredits = ledger.pendingCredits.add(amount);
            } else {
                ledger.expected = ledger.expected.add(amount).max(BigDecimal.ZERO);
                ledger.staleRaw = rawAfter;
            }
            keep = VAULT_LEDGERS.containsKey(uuid);
        }
        if (keep)
            ensureVaultReconciler();
    }

    private static void releaseLedger(UUID uuid, VaultLedger ledger, BigDecimal confirmed) {
        BigDecimal withCredits = confirmed.add(ledger.pendingCredits);
        if (ledger.pendingCredits.compareTo(BigDecimal.ZERO) <= 0 || near(confirmed, withCredits)) {
            VAULT_LEDGERS.remove(uuid, ledger);
            return;
        }
        ledger.expected = withCredits.max(BigDecimal.ZERO);
        ledger.staleRaw = confirmed;
        ledger.pendingCredits = BigDecimal.ZERO;
    }

    private static boolean usableReading(BigDecimal reading, BigDecimal staleRaw, BigDecimal before, BigDecimal delta) {
        if (staleRaw != null && near(reading, staleRaw))
            return false;
        return near(reading.subtract(before), delta);
    }

    private static boolean near(BigDecimal left, BigDecimal right) {
        return left.subtract(right).abs().compareTo(BALANCE_TOLERANCE) <= 0;
    }

    private static void ensureVaultReconciler() {
        if (vaultReconcileTask != null)
            return;
        vaultReconcileTask = Bukkit.getScheduler().runTaskTimer(BankPlus.INSTANCE(),
                BPEconomy::reconcileOpenLedgers, 20L, 20L);
    }

    public static void stopVaultReconciler() {
        cancelVaultReconciler();
        synchronized (VAULT_LOCK) {
            VAULT_LEDGERS.clear();
        }
    }

    private static void cancelVaultReconciler() {
        if (vaultReconcileTask != null) {
            vaultReconcileTask.cancel();
            vaultReconcileTask = null;
        }
    }

    private static void reconcileOpenLedgers() {
        Economy economy = BankPlus.INSTANCE().getVaultEconomy();
        if (economy == null)
            return;

        List<UUID> pending;
        synchronized (VAULT_LOCK) {
            if (VAULT_LEDGERS.isEmpty()) {
                cancelVaultReconciler();
                return;
            }
            pending = new ArrayList<>(VAULT_LEDGERS.keySet());
        }
        for (UUID uuid : pending) {
            Player player = Bukkit.getPlayer(uuid);
            if (player == null || !player.isOnline())
                continue;
            BigDecimal raw = BigDecimal.valueOf(economy.getBalance(player));
            synchronized (VAULT_LOCK) {
                spendableVaultBalance(uuid, raw);
            }
        }
        synchronized (VAULT_LOCK) {
            if (VAULT_LEDGERS.isEmpty())
                cancelVaultReconciler();
        }
    }

    private <T> CompletableFuture<T> runSync(Supplier<T> supplier) {
        CompletableFuture<T> future = new CompletableFuture<>();
        Runnable task = () -> {
            try {
                future.complete(supplier.get());
            } catch (Throwable t) {
                future.completeExceptionally(t);
            }
        };

        if (Bukkit.isPrimaryThread())
            task.run();
        else
            Bukkit.getScheduler().runTask(BankPlus.INSTANCE(), task);
        return future;
    }

    private <T> CompletableFuture<T> runAsync(Supplier<T> supplier) {
        CompletableFuture<T> future = new CompletableFuture<>();
        Bukkit.getScheduler().runTaskAsynchronously(BankPlus.INSTANCE(), () -> {
            try {
                future.complete(supplier.get());
            } catch (Throwable t) {
                future.completeExceptionally(t);
            }
        });
        return future;
    }

    private static final class VaultLedger {

        private BigDecimal expected;
        private BigDecimal staleRaw;
        private BigDecimal pendingCredits = BigDecimal.ZERO;

        private VaultLedger(BigDecimal raw) {
            this.expected = raw.max(BigDecimal.ZERO);
            this.staleRaw = raw;
        }
    }

    private static class Holder {

        private BigDecimal money = BigDecimal.ZERO, debt = BigDecimal.ZERO;
        private int bankLevel = 1;

        public void setMoney(BigDecimal money) {
            this.money = money.max(BigDecimal.ZERO);
        }

        public void setDebt(BigDecimal debt) {
            this.debt = debt.max(BigDecimal.ZERO);
        }

        public void setBankLevel(int bankLevel) {
            this.bankLevel = Math.max(1, bankLevel);
        }
    }
}
