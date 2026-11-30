package org.synesis.cli.bootstrap;

import org.synesis.cli.terminal.StatusRenderer;
import org.synesis.cli.terminal.Terminal;
import org.synesis.link.identity.IdentityBootstrap;
import org.synesis.link.onboarding.Onboarding;
import org.synesis.workspace.application.ProjectApplicationService;
import org.synesis.workspace.application.constraint.ConstraintApplicationService;
import org.synesis.workspace.application.guardrail.GuardrailApplicationService;
import org.synesis.workspace.application.hook.HookApplicationService;
import org.synesis.workspace.application.provider.ProviderApplicationService;

/**
 * Manual composition point for one CLI invocation.
 *
 * @param onboarding        Link onboarding façade
 * @param terminal          terminal boundary
 * @param projectService    project discovery and initialization service
 * @param constraintService constraint service
 * @param guardrailService  guardrail service
 * @param hookService       hook service
 * @param providerService   provider lifecycle service
 * @since 1.0
 */
public record CliRuntime(Onboarding onboarding, Terminal terminal, ProjectApplicationService projectService, ConstraintApplicationService constraintService,
                         GuardrailApplicationService guardrailService, HookApplicationService hookService, ProviderApplicationService providerService) {

    /**
     * Creates an injectable runtime for command tests and process execution, with the default services.
     *
     * @param onboarding Link façade
     * @param terminal   terminal boundary
     */
    public CliRuntime(Onboarding onboarding, Terminal terminal) {
        this(onboarding, terminal, new ProjectApplicationService(), new ConstraintApplicationService(), new GuardrailApplicationService(), new HookApplicationService(), new ProviderApplicationService());
    }

    /**
     * Creates a runtime with a supplied terminal and default Link profile.
     *
     * @param terminal terminal boundary
     * @return manually composed runtime
     */
    public static CliRuntime defaults(Terminal terminal) {
        return new CliRuntime(new Onboarding(IdentityBootstrap.defaultDirectory(), new StatusRenderer(terminal), Onboarding.stunServerFromEnvironment()), terminal);
    }
}
