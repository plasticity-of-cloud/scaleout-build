/*
 * Copyright © 2026 Plasticity.Cloud Limited & CoDriverLabs Limited. All rights reserved.
 */
package cloud.plasticity.scaleoutbuild.cli.command;

import java.util.concurrent.Callable;
import picocli.CommandLine;
import picocli.CommandLine.Command;
import picocli.CommandLine.ParentCommand;

/** {@code scaleout docker ...} — run ordinary Docker CLI commands against a remote MicroVM. */
@Command(
        name = "docker",
        description = "Run Docker commands against a dedicated remote Scaleout MicroVM",
        mixinStandardHelpOptions = true,
        subcommands = {DockerRunCommand.class})
public final class DockerCommand implements Callable<Integer> {

    @ParentCommand
    cloud.plasticity.scaleoutbuild.cli.ScaleoutCli parent;

    @Override
    public Integer call() {
        new CommandLine(this).usage(System.out);
        return 0;
    }
}