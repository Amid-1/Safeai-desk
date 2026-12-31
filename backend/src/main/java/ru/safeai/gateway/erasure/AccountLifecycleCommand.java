// SafeAI-Desk/backend/src/main/java/ru/safeai/gateway/erasure/AccountLifecycleCommand.java
package ru.safeai.gateway.erasure;

import org.springframework.core.env.StandardEnvironment;
import java.util.UUID;

/** Одно действие на изолированный процесс. Секреты поступают из окружения своей роли. */
public final class AccountLifecycleCommand {
    private AccountLifecycleCommand() {}

    public static void main(String[] args) {
        try {
            var service = new AccountLifecycleService(new StandardEnvironment());
            if (args.length==2 && args[0].equals("prepare")) {
                service.prepare(UUID.fromString(args[1]));
                System.out.println("LOCAL_ACCESS_DISABLED");
            } else if (args.length==1 && args[0].equals("dispatch")) {
                System.out.println(service.dispatch() ? "LOGOUT_CONFIRMED" : "NO_READY_JOB");
            } else throw new IllegalArgumentException();
        } catch (Exception failure) {
            System.err.println("R6_NOT_CONFIRMED");
            System.exit(1);
        }
    }
}
