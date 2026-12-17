package net.firedevops.firemud.accountservice.config;

import net.firedevops.firemud.common.prev1.PreV1GateWaivers;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;

/**
 * Pre-v1 composition (ADR 0185) of Account's interim JWT signer lifecycle for Compose smoke.
 *
 * <p>The waiver composes the shared protected signer lifecycle without scheduling fixture-authored
 * readiness. Installed qualification owns genuine per-Pod invocation and promotion proof.
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = PreV1GateWaivers.PROPERTY, havingValue = "true")
@ConditionalOnProperty(
    prefix = "firemud.account.jwt-signer.materialization",
    name = "enabled",
    havingValue = "true")
@Import(AccountJwtSignerLifecycleComponents.class)
public class PreV1JwtSignerLifecycleConfiguration {}
