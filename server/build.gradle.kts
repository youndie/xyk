plugins {
    alias(wip.plugins.kotlinMultiplatform)
    alias(libs.plugins.sborkaKmp)
    alias(libs.plugins.sborkaLint)
    // Mutation testing (kaputt, through sborka): nothing is instrumented until `mutationTest` is
    // named; then the lines changed since origin/main are. docs/README.md, «Mutation testing».
    alias(libs.plugins.sborkaMutation)
    alias(wip.plugins.kotlinSerialization)
    // Generates `KoreBuildIdentity` — the version, the commit and the build time, as compiled-in
    // source. Kotlin/Native has neither resources nor a manifest, so `/version` has no other way to
    // know what it is serving. `commit` reads `unknown` wherever the build context has no `.git`
    // and no `SOURCE_COMMIT`/`GITHUB_SHA` is set (the wiring is below the plugins block).
    alias(libs.plugins.koreBuild)
}

// WHERE THE COMMIT COMES FROM WHEN `.git` IS NOT THERE.
//
// The plugin asks git and degrades to `unknown`, which is honest but is usually a value that WAS
// available and had no way in: a Docker context excludes `.git`, a mutagen replica has none, and
// an rsync'd build tree has none either. Every binary this service has shipped from such a tree
// answers `/version` with `commit: unknown`, and a binary that cannot be traced to a revision
// cannot be a baseline for anything.
//
// kore's plugin already takes a commit for exactly this (kore #71); nothing here needed changing
// but the wiring. It is read from the environment rather than a Gradle property because the
// things that know the sha — CI, a container build, a copy script — set environment variables.
//
//   SOURCE_COMMIT=$(git rev-parse --short=12 HEAD) ./gradlew :server:linkReleaseExecutableNative
//
// `GITHUB_SHA` is the fallback so an Actions build needs no extra step. Unset, git is asked
// exactly as before: this adds a path, it does not replace one.
tasks.named<io.github.youndie.kore.gradle.GenerateBuildIdentity>("generateKoreBuildIdentity") {
    commit.set(
        providers
            .environmentVariable("SOURCE_COMMIT")
            .orElse(providers.environmentVariable("GITHUB_SHA")),
    )
}

// NOT A LIBRARY: nothing resolves this module, so there is no consumer for a spelled-out public API.
kotlin {
    explicitApi = null
}

// TWO BUILD-TIME SWITCHES, AND BOTH EXIST TO ANSWER B-05 RATHER THAN TO BE CONFIGURATION.
//
// The brief carries a kill condition: if the curl dependency makes it impossible to link even the
// incoming half statically, that is a result. Answering it means four builds of the same source —
// engine present or absent, linked dynamically or statically — so both are properties rather than
// edits, and the four runs are `dev/static-probe.sh`.
//
// `xyk.httpClient` also decides which `actual fun httpEngineMarker()` is compiled in, because a
// dependency nothing calls is a dependency `--gc-sections` removes: without a reachable call site
// the "with curl" arm would measure a binary that contains no curl.
val withHttpClient = (project.findProperty("xyk.httpClient") as String?)?.toBoolean() ?: false
val staticLinkRequested = (project.findProperty("xyk.staticLink") as String?)?.toBoolean() ?: false

// COMPILER ARGUMENTS THAT NOTHING HERE HAS AN OPINION ABOUT, so that diagnosing this binary does
// not require editing this file. The one that prompted it is `-Xruntime-logs=gc=info`, which is
// the only way to see what the collector is doing and is a `freeCompilerArgs` entry, so without a
// property it can only be had by a local patch — and a measurement taken on a patched build is a
// measurement of something that was never shipped.
//
//   ./gradlew :server:linkReleaseExecutableNative -Pxyk.extraCompilerArgs=-Xruntime-logs=gc=info
//
// Space-separated for several. Deliberately unvalidated: this is an escape hatch, and a list of
// blessed arguments would be the same edit-to-diagnose problem one level up. An argument that
// contradicts one set above wins or loses by the compiler's own rules, not by anything here.
val extraCompilerArgs =
    (project.findProperty("xyk.extraCompilerArgs") as String?)
        ?.split(" ")
        ?.filter { it.isNotBlank() }
        .orEmpty()

// WHICH ALLOCATOR THE BINARY IS LINKED WITH, as a property rather than an edit, because the two
// criteria had to compare arms and a measurement whose variants are produced by editing a file is a
// measurement nobody can repeat. **`paged-off` is what ships** — B-28 took `-Xallocator=std` and then
// found it deprecated in favour of the binary option, which measured 5/5 at the same limit. The
// arms stay so the decision can be re-run rather than re-argued.
//
//   -Pxyk.allocator=paged-off -Xbinary=pagedAllocator=false                  (default here)
//   -Pxyk.allocator=std       -Xallocator=std            — the same allocator, deprecated spelling
//   -Pxyk.allocator=fixed16   binaryOption("fixedBlockPageSize", "16")
//   -Pxyk.allocator=default   the Kotlin/Native default, 256 KiB pages
//
// The fourth arm, `MALLOC_ARENA_MAX=2`, is an environment variable on the runtime image and needs no
// build of its own.
val allocator = (project.findProperty("xyk.allocator") as String?) ?: "paged-off"

// WHETHER THE OUTBOUND HALF ACTUALLY SENDS. A measurement axis, not a deployment one: `noop` keeps
// the engine linked and the whole delivery path running and removes the request alone, which is the
// only way to tell curl apart from sqlx4k and the worker loop in a statically linked binary where
// `smaps` shows one mapping for all three (B-30). It refuses to combine with a build that has no
// engine, because then there is nothing to hold still.
val outbound = (project.findProperty("xyk.outbound") as String?) ?: "real"
require(outbound in setOf("real", "noop")) { "xyk.outbound is '$outbound'; it is 'real' or 'noop'" }
require(outbound == "real" || withHttpClient) {
    "xyk.outbound=noop needs -Pxyk.httpClient=true: without an engine there is no request to remove"
}

// Printed at configuration time, and it stays: the variant a binary was linked with is the one fact
// a size measurement of it cannot be read without, and it is not visible in the artefact.
logger.lifecycle(
    "xyk build: httpClient=$withHttpClient outbound=$outbound " +
        "staticLink=$staticLinkRequested allocator=$allocator",
)

kotlin {
    jvm()

    // ONE NATIVE TARGET, NAMED BY THE HOST, and the name is `native` on purpose: the source set is
    // then `nativeMain` on every machine, so `expect/actual` and the Dockerfile's COPY path do not
    // change when the build moves between the Mac and the Linux box. The shipping target is
    // linuxX64; macosArm64 exists so the suite runs where the editor is.
    val hostOs = System.getProperty("os.name")
    val arch = System.getProperty("os.arch")

    // chronik's native variant is `linuxX64` ONLY. Naming that here, once, keeps the reason next to
    // the consequence: on the Mac the native suite compiles without the delivery half rather than
    // failing to resolve, and the loss is stated rather than discovered.
    val chronikOnThisHost = hostOs == "Linux" && (arch == "x86_64" || arch == "amd64")

    // kafkakn's native variant is `linuxX64` ONLY as well, and the same expression is written twice
    // rather than shared: the two upstreams are separate publications and the day one of them grows
    // a target is the day a single flag would quietly speak for both.
    val kafkaknOnThisHost = hostOs == "Linux" && (arch == "x86_64" || arch == "amd64")
    val nativeTarget =
        when {
            hostOs == "Mac OS X" && arch == "aarch64" -> macosArm64("native")
            hostOs == "Linux" && (arch == "x86_64" || arch == "amd64") -> linuxX64("native")
            hostOs == "Linux" && arch == "aarch64" -> linuxArm64("native")
            else -> throw GradleException("Host $hostOs/$arch is not one this service is built on.")
        }

    // STATIC ONLY ON A LINUX HOST, and only when asked. The recipe pins five `konan.properties`
    // keys, which JetBrains reserve the right to change in any patch release — it breaks loudly, as
    // a link error, but only where it is used, which is why it is a flag and not the default until
    // B-18 decides the image.
    //
    // `linkerKonanFlags` below is THE STOCK VALUE WITH `-Bdynamic` REMOVED and nothing else. It has
    // to be read out of `konan.properties` rather than rewritten from meaning: its value continues
    // onto a second line, and a version written from scratch loses `--gc-sections` and costs
    // 316 488 bytes for nothing. That mistake has been made once already, elsewhere.
    val staticLinux =
        staticLinkRequested &&
            nativeTarget.name == "native" &&
            System.getProperty("os.name") == "Linux"

    nativeTarget.apply {
        binaries {
            executable {
                entryPoint = "io.github.youndie.xyk.main"

                // `-Xallocator=std`, AND THESE ARE XYK'S OWN NUMBERS — the line above used to quote
                // another service's and said that whatever B-20 and B-21 measured would replace it.
                // They have.
                //
                // The mechanism is unchanged and is why an allocator is chosen at all: Kotlin/Native
                // keeps a page per size class PER THREAD for as long as that thread lives, so
                // resident memory follows the thread count rather than the live heap, and no GC
                // setting bounds it — these are pages, not objects.
                //
                // Measured on `bench-a` (4 cpu), generator on a second machine, at the declared
                // scenario of 2 000 rps over 200 connections:
                //
                //   memory, 64 MiB limit, ten interleaved rounds, control dead at 6 MiB:
                //     fixedBlockPageSize=16   1/10 survived   (its one survivor peaked ABOVE the limit)
                //     -Xallocator=std        10/10 survived   54.9–65.7 MB, 56–108 threads
                //
                //   throughput, three interleaved rounds, first discarded, 0 % failed in every arm:
                //     fixedBlockPageSize=16   437 rps (423–452)   control 434
                //     -Xallocator=std         379 rps (375–384)   control 331
                //
                // **The swap costs 13 % of ingest throughput and buys the memory criterion.** It is
                // an easy trade only because the throughput criterion does not distinguish them:
                // 2 000 rps is met by neither, on this host, by a wide margin (B-20). One criterion
                // separates the arms and the other does not, so the one that separates decides.
                //
                // The inherited warning — "`-Xallocator=std` measured worse on a service with SQLite
                // on the request path" — was true where it was measured and does not transfer here.
                // It is kept in research §1.8 rather than deleted, because the next service will
                // inherit it again and should inherit the correction with it.
                when (allocator) {
                    "fixed16" -> binaryOption("fixedBlockPageSize", "16")

                    // `-Xallocator=std` IS DEPRECATED AND THE COMPILER NAMES ITS REPLACEMENT:
                    // "Std allocator is deprecated in Kotlin/Native compiler and will be removed in
                    // the future. Please consider using -Xbinary=pagedAllocator=false compiler flag
                    // instead." Shipping a flag that is scheduled for removal is a build that breaks
                    // on a Kotlin upgrade, and it breaks in the one place this service cannot afford
                    // it — the allocator its memory criterion depends on.
                    //
                    // Both spellings are kept, and the swap was verified rather than assumed. The
                    // binaries differ by md5 — which proves nothing either way, since a build stamp
                    // differs too — so the memory arm was re-run, five interleaved rounds at 64 MiB
                    // under the declared load with the control dead twice out of two:
                    //
                    //   -Xallocator=std                5/5 survived, 56 760–65 348 kB, 57–81 threads
                    //   -Xbinary=pagedAllocator=false  5/5 survived, 60 904–65 852 kB, 85–121 threads
                    //
                    // Both meet the criterion. They are not identical — the replacement sits closer
                    // to the limit and runs more threads — so the deprecated spelling stays
                    // available rather than being deleted.
                    "std" -> freeCompilerArgs += "-Xallocator=std"

                    "paged-off" -> freeCompilerArgs += "-Xbinary=pagedAllocator=false"

                    "default" -> Unit

                    else -> throw GradleException("xyk.allocator must be fixed16, std, paged-off or default")
                }

                // Last, so that an argument passed in can override one set above rather than
                // being silently overridden by it.
                freeCompilerArgs += extraCompilerArgs

                if (staticLinux) {
                    linkerOpts("-static", "--no-dynamic-linker", "-L/usr/lib/x86_64-linux-gnu")
                    // The one thing the curl engine needs from the system: its klib carries
                    // libcurl.a, libnghttp2.a, libssl.a and libcrypto.a inside itself, and asks for
                    // zlib. Harmless when the engine is absent.
                    if (withHttpClient) linkerOpts("-lz")
                    freeCompilerArgs +=
                        "-Xoverride-konan-properties=" +
                        "targetSysRoot.linux_x64=/;" +
                        "crtFilesLocation.linux_x64=usr/lib/x86_64-linux-gnu;" +
                        "libGcc.linux_x64=usr/lib/gcc/x86_64-linux-gnu/13;" +
                        "linkerGccFlags=-lgcc -lgcc_eh -lc;" +
                        "linkerKonanFlags.linux_x64=-Bstatic -lstdc++ -ldl -lm -lpthread " +
                        "--defsym __cxa_demangle=Konan_cxa_demangle --gc-sections"
                }
            }
        }
    }

    sourceSets {
        commonMain.dependencies {
            implementation(project.dependencies.platform(libs.koin.bom))
            implementation(libs.koin.core)

            implementation(libs.kotlincrypto.hash.sha2)
            implementation(libs.kotlincrypto.hmac.sha2)
            implementation(libs.kotlincrypto.random)

            implementation(libs.kore.core)
            implementation(libs.kore.ktor)

            implementation(libs.kotlinx.coroutines.core)
            implementation(libs.kotlinx.datetime)
            implementation(libs.kotlinx.serialization.json)
            implementation(libs.okio)
            implementation(libs.sqlx4k.sqlite)

            implementation(ktorLibs.server.cio)
            implementation(ktorLibs.server.core)
            implementation(ktorLibs.server.contentNegotiation)
            implementation(ktorLibs.server.resources)
            implementation(ktorLibs.server.statusPages)
            implementation(ktorLibs.serialization.kotlinx.json)
        }
        // The engine variant is a source directory rather than an `if` in the code: the two actuals
        // have different dependencies, and only one of them may reach the linker.
        getByName("nativeMain") {
            kotlin.srcDir(
                if (withHttpClient) "src/variants/with-curl/kotlin" else "src/variants/no-curl/kotlin",
            )
            // A second axis, and separate on purpose: `with-curl` carries the engine marker and the
            // TLS probe, which both arms below want unchanged.
            if (withHttpClient) {
                kotlin.srcDir("src/variants/outbound-$outbound/kotlin")
            }
            if (withHttpClient) {
                dependencies {
                    implementation(ktorLibs.client.curl)
                }
            }
        }

        commonTest.dependencies {
            implementation(kotlin("test"))
            implementation(libs.kotlinx.coroutines.test)
            implementation(libs.koin.test)
            // The application through HTTP, in memory: what a client is answered is decided in the
            // pipeline (StatusPages), where a test of a handler alone does not reach.
            implementation(ktorLibs.server.testHost)
        }

        // ON THE JVM CHRONIK IS A TEST DEPENDENCY AND NOTHING MORE: the JVM build never delivers,
        // and the delivery half takes chronik in `nativeMain` below. It publishes `jvm` and
        // `linuxX64` and no `macosArm64`, so where it is declared decides which hosts can still
        // build this repository at all.
        jvmTest.dependencies {
            // The jvm variant resolves on every host, which is why the check that xyk's copy of
            // chronik's DDL still matches chronik's own lives in the JVM suite: it is the one
            // place that guard can run on the Mac as well as on the Linux box.
            implementation(libs.chronik.core)
            implementation(libs.chronik.sqlx4k.sqlite)
        }

        // The conformance kit runs against the driver that SHIPS, which is the Rust one — sqlx4k is
        // two drivers, and a kit green on Xerial says nothing about the binary in the image
        // (research §1.11). So it is declared on the native suite, and only where chronik has a
        // variant for it.
        // The delivery half is a source directory rather than an `if` in the code, exactly like the
        // engine variant above and for the same reason: chronik has no `macosArm64` variant, so the
        // two actuals have different dependencies and only one of them may reach the compiler.
        getByName("nativeMain") {
            kotlin.srcDir(
                if (chronikOnThisHost) "src/variants/with-chronik/kotlin" else "src/variants/no-chronik/kotlin",
            )
            if (chronikOnThisHost) {
                dependencies {
                    implementation(libs.chronik.core)
                    implementation(libs.chronik.sqlx4k.sqlite)
                }
            }
        }

        // THE KAFKA SINK, on the same axis and for the same reason. The klib carries librdkafka and
        // its TLS stack as static archives, so a target kafkakn does not publish for is a target
        // this source set cannot even compile against — and the Mac is one. `no-kafka` keeps the
        // suite building there, and the loss is a sink that is always absent rather than a build
        // that fails to resolve.
        getByName("nativeMain") {
            kotlin.srcDir(
                if (kafkaknOnThisHost) "src/variants/with-kafka/kotlin" else "src/variants/no-kafka/kotlin",
            )
            if (kafkaknOnThisHost) {
                dependencies {
                    implementation(libs.kafkakn.core)
                }
            }
        }

        if (chronikOnThisHost) {
            getByName("nativeTest") {
                kotlin.srcDir("src/variants/with-chronik-test/kotlin")
                dependencies {
                    implementation(libs.chronik.conformance)
                }
            }
        }
    }
}
