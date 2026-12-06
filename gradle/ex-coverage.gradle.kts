// [EX] Iris-EX 전용 빌드 설정 — upstream 에 없는 파일입니다.
// app/build.gradle.kts 의 `plugins { }` 블록 다음에 넣은 `apply(from = "../gradle/ex-coverage.gradle.kts")` 한 줄로 붙습니다 (docs/UPSTREAM.md).
//
//  - 단위 테스트 전용 의존성 (upstream 의 gradle/libs.versions.toml 을 건드리지 않으려고 여기 둡니다)
//  - 단위 테스트 환경: android.jar 스텁의 기본값 반환, 테스트용 작업 폴더, 클래스패스의 `assets/`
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

// 단위 테스트의 android.jar 는 구현이 없는 스텁이라 기본 설정에서는 무엇을 불러도 예외를 던집니다.
// 기본값을 돌려주게 해서(생성자·void 메서드는 아무 일도 하지 않음) `android.os.FileObserver` 를 상속한
// ex/InotifyWatcher 를 JVM 에서 만들고 불러 볼 수 있게 합니다. inotify 가 실제로 이벤트를 주는지는 여기서
// 확인되지 않습니다 — 기기·redroid 에서 봅니다 (docs/ROADMAP.md).
// (적용된 스크립트에서는 AGP 타입이 보이지 않아 Groovy 식 접근을 씁니다: android.testOptions.unitTests.returnDefaultValues = true)
extensions.getByName("android").withGroovyBuilder {
    getProperty("testOptions")!!.withGroovyBuilder {
        getProperty("unitTests")!!.withGroovyBuilder {
            setProperty("returnDefaultValues", true)
        }
    }
}

// DefaultWiringTest 는 가짜를 넣지 않은 기본 연결(ExDeps.default)을 확인합니다. 그 연결이 닿는 기기 쪽 자리를
// 빌드 폴더로 돌립니다:
//  - 작업 폴더(토큰 파일, 자체 서명 인증서)와 설정 파일 → build/tmp/ex-test/
//  - APK 의 assets/ (upstream AssetManager 가 클래스패스의 `assets/…` 로 읽음) → jar 로 묶어 테스트 클래스패스에
val exTestAssets = tasks.register<Jar>("exTestAssets") {
    description = "Packs src/main/assets as assets/** so unit tests read them from the classpath the way the APK does"
    archiveFileName.set("ex-test-assets.jar")
    destinationDirectory.set(layout.buildDirectory.dir("ex-test"))
    from("src/main/assets") { into("assets") }
}

dependencies {
    "testRuntimeOnly"(files(exTestAssets))
}

tasks.withType<Test>().configureEach {
    dependsOn(exTestAssets)
    // 테스트를 돌리는 사람의 셸에 있는 IRIS_* (토큰, 토큰 파일 위치 등)를 물려받지 않습니다 —
    // 결과가 환경에 따라 달라지지 않고, 빌드 폴더 밖의 파일을 건드리지 않게.
    environment.keys.filter { it.startsWith("IRIS_") }.forEach { environment.remove(it) }
    val exTestDir = layout.buildDirectory.dir("tmp/ex-test").get().asFile
    environment("IRIS_WORK_DIR", File(exTestDir, "work").path)
    environment("IRIS_CONFIG_PATH", File(exTestDir, "config.json").path)
}

configure<JacocoPluginExtension> {
    // 0.8.14 부터 kotlinx.serialization 컴파일러 플러그인이 만든 코드를 걸러 냅니다(그 전 판은 JSON 으로는
    // 지나갈 수 없는 `decodeSequentially` 분기를 우리 코드의 분기로 셉니다).
    toolVersion = "0.8.16"
}

// 하한: ex/ 의 모든 줄과 모든 분기. Codecov 는 분기 중 일부만 실행된 줄을 빠진 줄로 세므로,
// 배지가 100% 이려면 줄과 분기가 둘 다 100% 여야 합니다. 제외 주석·필터로 맞추지 않습니다 (CONTRIBUTING.md).
val exMinimumLineCoverage = "1.00"
val exMinimumBranchCoverage = "1.00"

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
    description = "Fails when line or branch coverage of party/qwer/iris/ex/** drops below the floor"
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
            limit {
                counter = "BRANCH"
                value = "COVEREDRATIO"
                minimum = exMinimumBranchCoverage.toBigDecimal()
            }
        }
    }
}
