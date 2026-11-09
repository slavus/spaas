package net.slavus.spaas.adopt;

import java.util.Set;

/**
 * Compose projekti koje otkrivanje izostavlja jer pripadaju spaasu i ne smiju se "preuzeti": {@code spaas},
 * {@code spaas-caddy}, {@code spaas-node}, projekt kontrolera (onaj čiji je kontejner {@code selfContainerId}, pa
 * i svaki projekt s istim radnim direktorijem), provjere vraćanja {@code <servis>-verify} za upravljane servise i
 * svaki projekt čiji je radni direktorij ispod {@code <basePath>/.verify/}.
 *
 * @param managedServices imena upravljanih servisa (za {@code <servis>-verify})
 * @param basePath bazna putanja servisa na nodeu (null: bez pravila za {@code .verify})
 * @param selfContainerId ID (ili njegov prefiks, npr. HOSTNAME kontejnera) kontrolera na ovom nodeu, ili null
 */
public record DiscoveryExclusions(Set<String> managedServices, String basePath, String selfContainerId) {

    private static final Set<String> SPAAS_PROJECTS = Set.of("spaas", "spaas-caddy", "spaas-node");

    public DiscoveryExclusions {
        managedServices = managedServices == null ? Set.of() : Set.copyOf(managedServices);
    }

    /** Samo spaasova imena projekata. */
    public static DiscoveryExclusions none() {
        return new DiscoveryExclusions(Set.of(), null, null);
    }

    boolean isSelf(String containerId) {
        return selfContainerId != null && selfContainerId.length() >= 12 && containerId != null
                && containerId.startsWith(selfContainerId);
    }

    boolean excludes(String project, String workingDir, String controllerDir) {
        if (SPAAS_PROJECTS.contains(project)) {
            return true;
        }
        if (project.endsWith("-verify")
                && managedServices.contains(project.substring(0, project.length() - "-verify".length()))) {
            return true;
        }
        if (workingDir == null || workingDir.isEmpty()) {
            return false;
        }
        if (controllerDir != null && workingDir.equals(controllerDir)) {
            return true;
        }
        if (basePath != null) {
            String base = basePath.endsWith("/") ? basePath : basePath + "/";
            return workingDir.startsWith(base + ".verify/");
        }
        return false;
    }
}
