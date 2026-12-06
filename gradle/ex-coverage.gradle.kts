// [EX] Iris-EX 전용 빌드 설정 — upstream 에 없는 파일입니다.
// app/build.gradle.kts 의 `plugins { }` 블록 다음에 넣은 `apply(from = "../gradle/ex-coverage.gradle.kts")` 한 줄로 붙습니다 (docs/UPSTREAM.md).
//
//  - 단위 테스트 전용 의존성 (upstream 의 gradle/libs.versions.toml 을 건드리지 않으려고 여기 둡니다)
//  - ex/ 코드의 JaCoCo 커버리지: `:app:exCoverageReport`, 하한 검사 `:app:exCoverageVerify`
//
// 커버리지 범위는 우리 코드(party/qwer/iris/ex/**)뿐입니다. upstream 코드는 upstream 에서 관리하고,
// 대부분 실제 기기(카카오톡 DB, hidden API)가 있어야 돌기 때문에 JVM 단위 테스트 수치에 넣지 않습니다.

apply(plugin = "jacoco")

val exCatalog = extensions.getByType<VersionCatalogsExtension>().named("libs")

dependencies {
    // ExServer 의 인증 인터셉터를 소켓 없이 확인하는 Ktor 테스트 호스트. 버전은 upstream 의 ktor 를 따라갑니다.
    "testImplementation"("io.ktor:ktor-server-test-host:${exCatalog.findVersion("ktorVersion").get().requiredVersion}")
}

configure<JacocoPluginExtension> {
    toolVersion = "0.8.13"
}

// 줄 커버리지 하한. 실제 수치보다 낮게 잡아 두고, 수치가 오르면 같이 올립니다.
val exMinimumLineCoverage = "0.90"

val exClasses = fileTree(layout.buildDirectory.dir("tmp/kotlin-classes/debug")) {
    include("party/qwer/iris/ex/**")
}
val exSources = files("src/main/java")
val exExecutionData = layout.buildDirectory.file("jacoco/testDebugUnitTest.exec")

tasks.register<JacocoReport>("exCoverageReport") {
    group = "verification"
    description = "JaCoCo report for party/qwer/iris/ex/** from the debug unit tests"
    dependsOn("testDebugUnitTest")
    classDirectories.setFrom(exClasses)
    sourceDirectories.setFrom(exSources)
    executionData.setFrom(exExecutionData)
    reports {
        xml.required.set(true)
        xml.outputLocation.set(layout.buildDirectory.file("reports/ex-coverage/ex-coverage.xml"))
        html.required.set(true)
        html.outputLocation.set(layout.buildDirectory.dir("reports/ex-coverage/html"))
        csv.required.set(false)
    }
}

tasks.register<JacocoCoverageVerification>("exCoverageVerify") {
    group = "verification"
    description = "Fails when line coverage of party/qwer/iris/ex/** drops below the floor"
    dependsOn("testDebugUnitTest")
    classDirectories.setFrom(exClasses)
    sourceDirectories.setFrom(exSources)
    executionData.setFrom(exExecutionData)
    violationRules {
        rule {
            limit {
                counter = "LINE"
                value = "COVEREDRATIO"
                minimum = exMinimumLineCoverage.toBigDecimal()
            }
        }
    }
}
