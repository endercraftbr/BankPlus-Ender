package me.pulsi_.bankplus.placeholders.list;

import me.pulsi_.bankplus.bankSystem.BankUtils;
import me.pulsi_.bankplus.economy.BPEconomy;
import me.pulsi_.bankplus.placeholders.BPPlaceholder;
import org.bukkit.entity.Player;

import java.math.BigDecimal;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class BalancePercentagePlaceholder extends BPPlaceholder {

    private static final Pattern NUMBER_PATTERN = Pattern.compile("^([0-9]+(?:\\.[0-9]+)?)");

    @Override
    public String getIdentifier() {
        return "balance_percentage_";
    }

    @Override
    public String getPlaceholder(Player p, String target, String identifier) {
        String raw = identifier.replace(getIdentifier(), "");

        if (target != null) raw = raw.replace("{" + target + "}", "");

        Matcher matcher = NUMBER_PATTERN.matcher(raw);
        if (!matcher.find()) return "Invalid Number!";

        BigDecimal percentage;
        try {
            percentage = new BigDecimal(matcher.group(1));
        } catch (NumberFormatException e) {
            return "Invalid Number!";
        }

        if (percentage.compareTo(BigDecimal.ZERO) < 0) return "Invalid Number!";

        BigDecimal balance;
        if (target == null) {
            balance = BPEconomy.getBankBalancesSum(p);
        } else {
            if (!BankUtils.exist(target)) return bankDoesNotExist;
            balance = BPEconomy.get(target).getBankBalance(p);
        }

        BigDecimal result = balance.multiply(percentage).divide(BigDecimal.valueOf(100));
        return getFormat(identifier, result);
    }
}
