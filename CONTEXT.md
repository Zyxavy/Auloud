# Auloud work packages

## Inputs

- Working: the requested change and its work package in the [slice plan index](docs/plans/README.md).
- Reference: `docs/agent-workflow.md`, `docs/04-Roadmap.md`, and `docs/03-BundleSpec.md`.
- Reference when tracing impact: `map/effects/CONTEXT.md`.

## Process

1. Use the roadmap and the relevant plan to identify the work package and its acceptance check. Consult [prior decisions](docs/DECISIONS.md) when a change crosses a design boundary.
2. Follow the affected source and tests from the [System map](map/AGENTS.md). Read the contract for the task and the files it names.
3. Make the change and run the checks named by the plan and the [workflow guide](docs/agent-workflow.md#commands).

## Outputs

The change and checks live with the owning project. The plan and roadmap track verified status. The decision log records decisions and surprises.

## Check

For each acceptance criterion, report the command or artifact, observed result, and any skips or gaps. Reproduce defects before fixing them when practical. Turn recurring corrections into a design constraint or regression check. Review the diff and record outstanding tablet or Windows owner checks in the plan before marking work complete.

The build roots keep their toolchain names because CI, Gradle, Cargo, and tests use those paths. The work-package sequence is defined here and in the slice plans.
