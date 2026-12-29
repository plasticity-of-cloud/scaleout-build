# 2.0 namespace migration: `ai.codriverlabs` to `cloud.plasticity`

Version 2.0 changes both the Maven coordinate and Java package root:

| Before | After |
|---|---|
| Maven group ID `ai.codriverlabs` | `cloud.plasticity` |
| Java package `ai.codriverlabs.scaleoutbuild` | `cloud.plasticity.scaleoutbuild` |
| Maven plugin coordinate `ai.codriverlabs:scaleout-build-maven-plugin` | `cloud.plasticity:scaleout-build-maven-plugin` |

This is intentionally a breaking release. Maven cannot relocate Java packages transparently, and a
relocation POM would not make consumers compiled against the old classes work. Existing projects must
update both dependency/plugin group IDs and every import.

## Consumer migration

### Maven dependency or plugin

```xml
<groupId>cloud.plasticity</groupId>
<artifactId>scaleout-build-maven-plugin</artifactId>
<version>2.0.0</version>
```

### Java imports

```java
// Before
import ai.codriverlabs.scaleoutbuild.controlplane.api.client.ControlPlaneClient;

// After
import cloud.plasticity.scaleoutbuild.controlplane.api.client.ControlPlaneClient;
```

### Maven Central release prerequisite

Before publishing 2.0.0, claim and verify the `cloud.plasticity` namespace in the Central Portal.
The GitHub release workflow and all consumer-facing snippets now use the new coordinate. Do not
release under this group ID until that verification is complete.

## Compatibility policy

- 1.x artifacts remain at `ai.codriverlabs` for existing consumers.
- 2.x artifacts use `cloud.plasticity` only.
- Pro modules use `cloud.plasticity` too and depend on the matching 2.x community artifact version.
- There is no source copy of community code in the Pro repository. Pro consumes released community
  artifacts or a locally installed community reactor during coordinated development.
