package com.github.ucchyocean.lunachat.test;

import com.github.ucchyocean.lunachat.api.Capability;
import com.github.ucchyocean.lunachat.api.ChannelId;
import com.github.ucchyocean.lunachat.api.ExternalMessageIdentity;
import com.github.ucchyocean.lunachat.api.ExternalMessageRequest;
import com.github.ucchyocean.lunachat.api.LunaChatApiProvider;
import com.github.ucchyocean.lunachat.api.LunaChatIntegrationApi;
import com.github.ucchyocean.lunachat.api.MessageAuthor;
import com.github.ucchyocean.lunachat.api.PublishStatus;
import com.github.ucchyocean.lunachat.api.RuntimeRole;
import com.velocitypowered.api.command.SimpleCommand;
import com.velocitypowered.api.event.Subscribe;
import com.velocitypowered.api.event.proxy.ProxyInitializeEvent;
import com.velocitypowered.api.event.proxy.ProxyShutdownEvent;
import com.velocitypowered.api.plugin.Dependency;
import com.velocitypowered.api.plugin.Plugin;
import com.velocitypowered.api.proxy.ProxyServer;
import com.google.inject.Inject;
import org.slf4j.Logger;

import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.CompletionException;

/** Test-only driver for the same Velocity API call used by LunaBridge. */
@Plugin(id = "lunachat-velocity-e2e-driver", name = "LunaChat Velocity E2E Driver", version = "1.0.0",
        dependencies = {@Dependency(id = "lunachat")})
public final class VelocityE2EDriver {
    private static final String COMMAND = "lcbridgee2e";
    private static final String IDENTITY_NAMESPACE = "lunabridge:discord";

    private final ProxyServer proxy;
    private final Logger logger;

    @Inject
    public VelocityE2EDriver(ProxyServer proxy, Logger logger) {
        this.proxy = proxy;
        this.logger = logger;
    }

    @Subscribe
    public void onInitialize(ProxyInitializeEvent event) {
        proxy.getCommandManager().register(COMMAND, new PublishCommand());
        logger.info("LunaChat Velocity E2E driver loaded; command /{} is test-only", COMMAND);
    }

    @Subscribe
    public void onShutdown(ProxyShutdownEvent event) {
        proxy.getCommandManager().unregister(COMMAND);
    }

    private final class PublishCommand implements SimpleCommand {
        @Override
        public boolean hasPermission(Invocation invocation) {
            // This plugin must only be installed in an isolated test proxy.
            return true;
        }

        @Override
        public void execute(Invocation invocation) {
            String[] args = invocation.arguments();
            if (args.length < 4 || !args[0].equalsIgnoreCase("publish")) {
                invocation.source().sendPlainMessage("Usage: /" + COMMAND
                        + " publish <channel-uuid> <external-message-id> <marker>");
                return;
            }

            final ExternalMessageRequest request;
            try {
                request = new ExternalMessageRequest(new ChannelId(args[1]),
                        new ExternalMessageIdentity(IDENTITY_NAMESPACE, args[2]),
                        new MessageAuthor.External(IDENTITY_NAMESPACE, "e2e-user", "Bridge E2E"),
                        String.join(" ", java.util.Arrays.copyOfRange(args, 3, args.length)),
                        Instant.now(), Duration.ofMinutes(5));
            } catch (RuntimeException invalid) {
                invocation.source().sendPlainMessage("LCBRIDGE_E2E_INVALID " + invalid.getMessage());
                return;
            }

            LunaChatIntegrationApi api = discoverApi();
            if (api == null) {
                invocation.source().sendPlainMessage("LCBRIDGE_E2E_UNAVAILABLE API_NOT_READY");
                return;
            }
            if (api.runtimeRole() != RuntimeRole.NETWORK_AUTHORITY
                    || !api.capabilities().contains(Capability.PUBLISH_EXTERNAL_MESSAGES)) {
                invocation.source().sendPlainMessage("LCBRIDGE_E2E_UNAVAILABLE WRONG_RUNTIME_ROLE");
                return;
            }

            api.messages().publishExternal(request).thenCompose(first -> {
                if (first.status() != PublishStatus.ACCEPTED) {
                    return java.util.concurrent.CompletableFuture.completedFuture(new ResultPair(first, null));
                }
                // Mirrors LunaBridge's retry contract: same provider identity and request,
                // retried only after the first API attempt has completed successfully.
                return api.messages().publishExternal(request)
                        .thenApply(second -> new ResultPair(first, second));
            }).whenComplete((results, failure) -> {
                if (failure != null) {
                    Throwable cause = failure instanceof CompletionException && failure.getCause() != null
                            ? failure.getCause() : failure;
                    logger.warn("LCBRIDGE_E2E_ERROR type={}", cause.getClass().getSimpleName());
                    invocation.source().sendPlainMessage("LCBRIDGE_E2E_ERROR "
                            + cause.getClass().getSimpleName());
                    return;
                }
                boolean sameId = results.second() != null
                        && results.first().messageId() != null
                        && results.first().messageId().equals(results.second().messageId());
                String status = "LCBRIDGE_E2E_RESULT first=" + results.first().status()
                        + " second=" + (results.second() == null ? "NOT_RETRIED" : results.second().status())
                        + " sameId=" + sameId;
                logger.info(status);
                invocation.source().sendPlainMessage(status);
            });
        }
    }

    private LunaChatIntegrationApi discoverApi() {
        return proxy.getPluginManager().getPlugin("lunachat")
                .flatMap(container -> container.getInstance())
                .filter(LunaChatApiProvider.class::isInstance)
                .map(LunaChatApiProvider.class::cast)
                .flatMap(provider -> provider.current())
                .orElse(null);
    }

    private record ResultPair(com.github.ucchyocean.lunachat.api.ExternalPublishResult first,
            com.github.ucchyocean.lunachat.api.ExternalPublishResult second) {}
}
