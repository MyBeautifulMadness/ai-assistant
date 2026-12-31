package com.aiassistant.sandbox;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

@EnabledIfEnvironmentVariable(named = "RUN_DEVELOPMENT_TEST", matches = "true")
class DevelopmentSandboxTest {
    private final DevelopmentSandbox sandbox = new DevelopmentSandbox(new DockerCli(),
            System.getenv().getOrDefault("PROJECT_DEVELOPMENT_IMAGE","assistant-game-checks:local"));

    @Test
    void partialAcceptsOnlyExistingModulesButFinalRequiresAllOfThem() {
        String image=sandbox.inspect();
        var files=Map.of("global.json","{\"sdk\":{\"version\":\"10.0.405\"}}");
        assertThat(check(files,image,false).passed()).isTrue();
        var result=check(files,image,true);
        assertThat(result.passed()).isFalse();
        assertThat(result.log()).contains("game/Rules");
        var broken=check(Map.of("scripts/a.py","if!"),image,false);
        assertThat(broken.passed()).isFalse();
        assertThat(broken.log()).contains("scripts/a.py");
    }

    @Test
    void runsPythonTestsAndRejectsAnEmptyOrFailingSuite() {
        var image=sandbox.inspect();
        String path="tests/tools/test_coverage_gate.py";
        String suite="""
                import unittest
                class Coverage(unittest.TestCase):
                    def test_threshold(self):
                        self.assertEqual(70, 70)
                """;
        var passed=check(Map.of(path,suite),image,false);
        assertThat(passed.passed()).as(passed.log()).isTrue();
        assertThat(passed.log()).contains("Python unittest");
        var failed=check(Map.of(path,suite.replace("70, 70","69, 70")),image,false);
        assertThat(failed.passed()).isFalse();
        assertThat(failed.log()).contains("test_threshold","69 != 70");
        assertThat(check(Map.of(path,"pass"),image,false).passed()).isFalse();
    }

    @Test
    void checksWorkflowDependenciesAndDoesNotAllowDroppingTheAdmissionJob() {
        var image=sandbox.inspect();
        String path=".github/workflows/pr-checks.yml";
        String workflow="""
                on: pull_request
                jobs:
                  build:
                    runs-on: ubuntu-latest
                    steps:
                      - run: exit 1
                """;
        var ok=check(Map.of(path,workflow),image,false);
        assertThat(ok.passed()).as(ok.log()).isTrue();
        assertThat(ok.log()).contains("GitHub Actions");
        for (String dependency:List.of("missing","build")) {
            var bad=check(Map.of(path,workflow.replace("runs-on:", "needs: "+dependency+"\n    runs-on:")),image,false);
            assertThat(bad.passed()).isFalse();
            assertThat(bad.log()).contains("needs");
        }
        var removed=check(Map.of(path,workflow,"tests/pr-admission.md","required"),image,false);
        assertThat(removed.passed()).isFalse();
        assertThat(removed.log()).contains("missing pr-checks admission");
    }

    @Test
    void compilesStandaloneScriptsEvenWithoutAClientProject() {
        String image=sandbox.inspect();
        String path="scripts/sample.cs";
        var broken=check(Map.of(path,"System.Console.WriteLine(MissingSymbol);"),image,false);
        assertThat(broken.passed()).isFalse();
        assertThat(broken.log()).contains("sample.cs","MissingSymbol");
        assertThat(check(Map.of(path,"System.Console.WriteLine(42);"),image,false).passed()).isTrue();
    }

    @Test
    void detectsInaccessibleMetadataAndRejectsRemovingTheCheck() {
        String image=sandbox.inspect();
        String script="""
                param($TemplatesRoot, $PackagesRoot)
                $ErrorActionPreference='Stop'
                if (!(Test-Path $TemplatesRoot)) { exit 1 }
                $package = "$PackagesRoot/coverlet.collector/6.0.4"
                if (!(Test-Path "$package/coverlet.collector.6.0.4.nupkg")) { exit 1 }
                if ((Get-Item -LiteralPath "$package/.nupkg.metadata").Length -le 0) { exit 1 }
                """;
        String path="scripts/check-toolchain.ps1";
        var result=check(Map.of(path,script),image,false);
        assertThat(result.passed()).isFalse();
        assertThat(result.log()).contains("check-toolchain.ps1",".nupkg.metadata");
        var weakened=check(Map.of(path,script.substring(0,script.indexOf("if ((Get-Item"))),image,false);
        assertThat(weakened.passed()).isFalse();
        assertThat(weakened.log()).contains("missing .nupkg.metadata");
        assertThat(check(Map.of(path,script.replace("Get-Item","Get-Item -Force")),image,false).passed()).isTrue();
    }

    private DevelopmentSandbox.Result check(Map<String,String> files, String image, boolean complete) {
        return sandbox.check(files,image,Instant.now().plusSeconds(120),complete);
    }
}
