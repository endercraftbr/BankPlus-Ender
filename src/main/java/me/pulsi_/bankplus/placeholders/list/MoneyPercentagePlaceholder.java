package me.pulsi_.bankplus.placeholders.list;

import me.pulsi_.bankplus.BankPlus;
import me.pulsi_.bankplus.bankSystem.Bank;
import me.pulsi_.bankplus.bankSystem.BankRegistry;
import me.pulsi_.bankplus.bankSystem.BankUtils;
import me.pulsi_.bankplus.placeholders.BPPlaceholder;
import org.bukkit.entity.Player;

import java.math.BigDecimal;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class MoneyPercentagePlaceholder extends BPPlaceholder {

    private static final Pattern NUMBER_PATTERN = Pattern.compile("^([0-9]+(?:\\.[0-9]+)?)");

    @Override
    public String getIdentifier() {
        return "money_percentage_";
    }

    @Override
    public String getPlaceholder(Player p, String target, String identifier) {
        if (!BankUtils.exist(target)) return bankDoesNotExist;

        String raw = identifier.replace(getIdentifier(), "");
        raw = raw.replace("{" + target + "}", "");

        Matcher matcher = NUMBER_PATTERN.matcher(raw);
        if (!matcher.find()) return "Invalid Number!";

        BigDecimal percentage;
        try {
            percentage = new BigDecimal(matcher.group(1));
        } catch (NumberFormatException e) {
            return "Invalid Number!";
        }

        if (percentage.compareTo(BigDecimal.ZERO) < 0) return "Invalid Number!";

        BigDecimal wallet = BigDecimal.valueOf(BankPlus.INSTANCE().getVaultEconomy().getBalance(p));
        BigDecimal amount = wallet.multiply(percentage).divide(BigDecimal.valueOf(100));

        Bank bank = BankRegistry.getBank(target);
        BigDecimal capacity = BankUtils.getCapacity(bank, p);
        if (capacity.compareTo(BigDecimal.ZERO) > 0) {
            BigDecimal balance = bank.getBankEconomy().getBankBalance(p);
            BigDecimal available = capacity.subtract(balance).max(BigDecimal.ZERO);
            amount = amount.min(available);
        }

        return getFormat(identifier, amount);
    }
}
