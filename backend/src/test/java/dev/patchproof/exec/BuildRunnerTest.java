package dev.patchproof.exec;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.patchproof.config.PatchProofProperties;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;

class BuildRunnerTest {

    private static BuildRunner runner(String workVolume) {
        var runner = new PatchProofProperties.Runner("docker", "maven", "m2", "2", "3g", workVolume, "node", "npm", "python", "py");
        var props = new PatchProofProperties("http://localhost", "/work", "/data", null, null, null, null, runner,
                null, null, null, null, null, null, null);
        return new BuildRunner(null, props);
    }

    @Test
    void bindMountsTheWorkingCopyWhenPatchProofRunsOnTheHost() {
        assertThat(runner(null).workspaceMount(Path.of("/work/attempts/7/repo")))
                .isEqualTo(List.of("-v", "/work/attempts/7/repo:/workspace"));
    }

    @Test
    void mountsOnlyTheWorkingCopyFolderOfTheSharedVolumeInAContainer() {
        assertThat(runner("patchproof-work").workspaceMount(Path.of("/work/attempts/7/repo/service")))
                .isEqualTo(List.of("--mount",
                        "type=volume,src=patchproof-work,dst=/workspace,volume-subpath=attempts/7/repo/service"));
    }

    @Test
    void refusesToMountAnythingOutsideTheWorkDirectory() {
        assertThatThrownBy(() -> runner("patchproof-work").workspaceMount(Path.of("/work/../data")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> runner("patchproof-work").workspaceMount(Path.of("/work")))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
