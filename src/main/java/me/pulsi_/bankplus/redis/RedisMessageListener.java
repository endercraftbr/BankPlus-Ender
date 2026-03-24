package me.pulsi_.bankplus.redis;

import me.pulsi_.bankplus.BankPlus;
import me.pulsi_.bankplus.values.ConfigValues;
import org.bukkit.Bukkit;
import redis.clients.jedis.JedisPubSub;

public class RedisMessageListener extends JedisPubSub {

    @Override
    public void onMessage(String channel, String message) {
        // Run on main thread or async depending on the need.
        // It's safer to schedule the task on the main thread for Bukkit API
        // interactions.

        Bukkit.getScheduler().runTask(BankPlus.INSTANCE(), () -> {
            try {
                if (channel.equals("bankplus:balance_update")) {
                    handleBalanceUpdate(message);
                    return;
                }

                // Messages are formatted as: INSTANCE_ID|ACTION|PAYLOAD...
                String[] parts = message.split("\\|");
                if (parts.length < 2)
                    return;

                String senderNode = parts[0];
                String action = parts[1];

                // Ignore if the message was sent by ourselves
                if (senderNode.equals(ConfigValues.getMultiInstanceNode())) {
                    return;
                }

                switch (channel) {
                    case "bankplus:interest":
                        handleInterestRequest(action, parts);
                        break;
                    case "bankplus:interest_reply":
                        handleInterestReply(action, parts);
                        break;
                    case "bankplus:interest_event":
                        handleInterestEvent(action, parts);
                        break;
                }
            } catch (Exception e) {
                BankPlus.INSTANCE().getLogger().warning("Error parsing Redis message: " + e.getMessage());
            }
        });
    }

    private void handleBalanceUpdate(String message) {
        // Canonical format: INSTANCE_ID|BANK_NAME|UUID
        // Legacy format: BANK_NAME|UUID
        String[] parts = message.split("\\|");
        String uuidStr;

        if (parts.length == 3) {
            String senderNode = parts[0];
            if (senderNode.equals(ConfigValues.getMultiInstanceNode()))
                return;
            uuidStr = parts[2];
        } else if (parts.length == 2) {
            uuidStr = parts[1];
        } else {
            BankPlus.INSTANCE().getLogger()
                    .warning("Invalid Redis payload for bankplus:balance_update: \"" + message + "\"");
            return;
        }

        try {
            java.util.UUID uuid = java.util.UUID.fromString(uuidStr);
            for (me.pulsi_.bankplus.economy.BPEconomy economy : me.pulsi_.bankplus.economy.BPEconomy.list()) {
                economy.invalidateLocalCache(uuid);
            }
        } catch (Exception e) {
            BankPlus.INSTANCE().getLogger().warning(
                    "Invalid UUID in Redis payload for bankplus:balance_update: \"" + message + "\"");
        }
    }

    private void handleInterestRequest(String action, String[] parts) {
        // We received REQUEST_ONLINE|TICK_ID
        if (action.equals("REQUEST_ONLINE") && parts.length >= 3) {
            String tickId = parts[2];
            BankPlus.INSTANCE().getInterest().replyOnlinePlayers(tickId);
        }
    }

    private void handleInterestReply(String action, String[] parts) {
        // We received REPLY_ONLINE|TICK_ID|UUID1,UUID2...
        if (action.equals("REPLY_ONLINE") && parts.length >= 4) {
            String tickId = parts[2];
            String uuids = parts[3];
            BankPlus.INSTANCE().getInterest().receiveOnlinePlayersReply(tickId, uuids);
        }
    }

    private void handleInterestEvent(String action, String[] parts) {
        // We received TICK|NOVO_TEMPO_MILLIS or RESTART|NOVO_TEMPO_MILLIS
        if (parts.length >= 3) {
            long newTime = Long.parseLong(parts[2]);
            if (action.equals("TICK")) {
                BankPlus.INSTANCE().getInterest().executeClientInterestEmissions(newTime);
            } else if (action.equals("RESTART")) {
                BankPlus.INSTANCE().getInterest().restartInterest(false);
            }
        }
    }
}
