import java.nio.file.{Files, StandardCopyOption}
import java.security.MessageDigest
import java.util.HexFormat

import scala.sys.process.*

import zio.json.ast.Json
import zio.sbt.githubactions.{ActionRef, Job, Step}

import scalanativecrossproject.NativePlatform
import sbtcrossproject.{CrossClasspathDependency, CrossProject, JVMPlatform}

enablePlugins(ZioSbtEcosystemPlugin, ZioSbtCiPlugin)

def withTestSetupUpdate(j: Job) = if (j.id == "test") {
  val startPubsub = Step.SingleStep(
    name = "Start up pubsub emulator",
    run = Some(
      "docker compose up -d && until curl -s http://localhost:8085; do printf 'waiting for pubsub...'; sleep 1; done && echo \"pubsub ready\""
    ),
  )
  // native tests link against libcurl (and libidn2), install it as the first step
  val installLibcurl = Step.SingleStep(
    name = "Install libcurl",
    run = Some("sudo apt-get update && sudo apt-get install -y libidn2-dev libcurl3-dev"),
  )
  j.withSteps(installLibcurl +: j.steps.flatMap {
    case s: Step.SingleStep if s.name.contains("Git Checkout")  => Seq(s, startPubsub)
    case s: Step.SingleStep if s.name.contains("Install libuv") => Nil
    case s                                                      => updatedBuildSetupStep(s)
  } *)
} else j

def withBuildSetupUpdate(j: Job) = j.withSteps(j.steps.flatMap(updatedBuildSetupStep) *)

def updatedBuildSetupStep(step: Step) = step match {
  case s: Step.SingleStep if s.name.contains("Setup Scala") => Nil
  case s: Step.SingleStep if s.name.contains("Setup SBT")   =>
    List(
      Step.SingleStep(
        name = "Setup build tools",
        uses = Some(ActionRef("VirtusLab/scala-cli-setup@main")),
        parameters = Map("apps" -> Json.Str("sbt"), "jvm" -> Json.Str("temurin:21")),
      )
    )
  case s: Step.SingleStep if s.name == "Test" =>
    List(s.copy(run = Some("sbt +test")))
  case s: Step.SingleStep if s.name == "Check all code compiles" =>
    List(s.copy(run = Some("sbt +Test/compile")))
  case s: Step.SingleStep if s.name == "Lint" =>
    List(s.copy(run = Some("sbt lint")))
  case s => List(s)
}

val _scala3 = "3.9.0"

val scala3Next = "3.9.0"

val _zioVersion = "2.1.28"

val sttpClient4Version = "4.2.0"

val jsoniterVersion = "2.45.0"

val codegenVersion = "0.0.18"

val scalaNativeCryptoVersion = "0.4.0"

inThisBuild(
  List(
    name         := "ZIO Google Cloud clients",
    zioVersion   := _zioVersion,
    organization := "com.anymindgroup",
    licenses     := Seq(License.Apache2),
    homepage     := Some(uri("https://anymindgroup.com")),
    scmInfo      := Some(
      ScmInfo(
        uri("https://github.com/AnyMindGroup/zio-gcp"),
        "scm:git:git@github.com:AnyMindGroup/zio-gcp.git",
      )
    ),
    developers := List(
      Developer(id = "rolang", name = "Roman Langolf", email = "rolang@pm.me", url = uri("https://github.com/rolang")),
      Developer(
        id = "dutch3883",
        name = "Panuwach Boonyasup",
        email = "dutch3883@hotmail.com",
        url = uri("https://github.com/dutch3883"),
      ),
      Developer(
        id = "qhquanghuy",
        name = "Huy Nguyen",
        email = "huy_ngq@flinters.vn",
        url = uri("https://github.com/qhquanghuy"),
      ),
    ),
    scala3             := _scala3,
    scalaVersion       := _scala3,
    crossScalaVersions := Seq(_scala3),
    versionScheme      := Some("early-semver"),
    evictionWarningOptions ~= (_.withConfigurations(List(Compile))),
    ciEnabledBranches  := Seq("master"),
    ciTestJobs         := ciTestJobs.value.map(withTestSetupUpdate),
    ciBuildJobs        := ciBuildJobs.value.map(withBuildSetupUpdate),
    ciLintJobs         := ciLintJobs.value.map(withBuildSetupUpdate),
    ciUpdateReadmeJobs := Nil,
    ciJvmOptions ++= Seq("-Xms2G", "-Xmx5G", "-Xss4M", "-XX:+UseG1GC"),
    ciDefaultJavaVersion := "21",
    ciTargetJavaVersions := Seq("21"),
    ciReleaseJobs        := ciReleaseJobs.value.map(withBuildSetupUpdate),
    pomIncludeRepository := { _ => false },
    publishMavenStyle    := true,
    publishTo            := {
      val centralSnapshots = "https://central.sonatype.com/repository/maven-snapshots/"
      if (isSnapshot.value) Some("central-snapshots" at centralSnapshots)
      else localStaging.value
    },
    ciReleaseJobs := ciReleaseJobs.value
      .map(withBuildSetupUpdate)
      .map(j =>
        j.withSteps(
          j.steps.map {
            case Step.SingleStep(name @ "Release", _, _, _, _, _, env, _) =>
              Step.SingleStep(
                name = name,
                run = Some(
                  """|echo "$PGP_SECRET" | base64 -d -i - > /tmp/signing-key.gpg
                     |echo "$PGP_PASSPHRASE" | gpg --pinentry-mode loopback --passphrase-fd 0 --import /tmp/signing-key.gpg
                     |(echo "$PGP_PASSPHRASE"; echo; echo) | gpg --command-fd 0 --pinentry-mode loopback --change-passphrase $(gpg --list-secret-keys --with-colons 2> /dev/null | grep '^sec:' | cut --delimiter ':' --fields 5 | tail -n 1)
                     |sbt 'publishSigned; sonaRelease'""".stripMargin
                ),
                env = env,
              )
            case s => s
          } *
        )
      ),
    // this overrides the default post release jobs generated by zio-sbt-ci which publish the docs to NPM Registry
    // can try to make it work with NPM later
    ciPostReleaseJobs          := Nil,
    ciCheckWebsiteBuildProcess := Nil,
  )
)

lazy val commonSettings = List(
  javacOptions ++= Seq("-source", "21"),
  Compile / scalacOptions ++= Seq("-source:future", "-rewrite", "-Wunused:imports"),
  Compile / scalacOptions --= sys.env.get("CI").fold(Seq("-Werror"))(_ => Nil),
  Test / scalacOptions --= Seq("-Werror"),
)

val noPublishSettings = List(
  publish         := {},
  publishLocal    := {},
  publishArtifact := false,
  publish / skip  := true,
)

lazy val gcpClientsCrossProjects: Seq[CrossProject] = for {
  (apiName, apiVersion) <- Seq(
                             "aiplatform"     -> "v1",
                             "iamcredentials" -> "v1",
                             "pubsub"         -> "v1",
                             "storage"        -> "v1",
                             "sheets"         -> "v4",
                             "bigquery"       -> "v2",
                             "cloudkms"       -> "v1",
                             // new clients can be added here
                             // 1. Place the specs into codegen/src/main/resources folder e.g.:
                             // curl 'https://redis.googleapis.com/$discovery/rest?version=v1' > codegen/src/main/resources/redis_v1.json
                             // 2. add to configuration here according to the json file name "redis_v1.json" like:
                             // "redis"          -> "v1",
                           )
  httpSource <- Seq("Sttp4")
  jsonCodec  <- Seq("Jsoniter")
  arrayType  <- Seq("ZioChunk")
  name        = s"zio-gcp-$apiName".toLowerCase()
  id          = s"$name-$apiVersion".toLowerCase()
} yield {
  CrossProject
    .apply(id = id, base = file(id))(JVMPlatform, NativePlatform)
    .settings(commonSettings)
    .dependsOn(zioGcpAuth)
    .settings(
      Compile / scalacOptions --= Seq("-Werror"),
      Compile / sourceGenerators += codegenTask(
        apiName = apiName,
        apiVersion = apiVersion,
        httpSource = httpSource,
        jsonCodec = jsonCodec,
        arrayType = arrayType,
      ),
      libraryDependencies ++= Seq(
        "com.softwaremill.sttp.client4"         %% "core"                  % sttpClient4Version,
        "com.github.plokhotnyuk.jsoniter-scala" %% "jsoniter-scala-core"   % jsoniterVersion,
        "com.github.plokhotnyuk.jsoniter-scala" %% "jsoniter-scala-macros" % jsoniterVersion % "compile-internal",
        "dev.zio"                               %% "zio"                   % _zioVersion,
      ),
    )
}

lazy val gcpClients: CompositeProject = new CompositeProject {
  override def componentProjects: Seq[Project] = gcpClientsCrossProjects.flatMap(_.componentProjects)
}

lazy val gcpClientsProjects: Seq[ProjectReference] = gcpClients.componentProjects.map(p => LocalProject(p.id))

lazy val codegenCli = taskKey[File]("Download and verify the Google REST API generator")
LocalRootProject / codegenCli := Def.uncached {
  // Pin these digests from the release's SHA256SUMS when updating codegenVersion.
  val (platform, sha256) = (sys.props("os.name"), sys.props("os.arch")) match {
    case ("Linux", "amd64" | "x86_64") =>
      "linux-x86_64" -> "995e4a004a77bdc308fb85eb7e2391bbcdd70e60ae2b70481a50c9f0b9197377"
    case ("Linux", "aarch64" | "arm64") =>
      "linux-arm64" -> "8310d17dd8d262a8115d77f2859f933e295b610599e4ebfab81bdb3c792abe1a"
    case ("Mac OS X", "aarch64" | "arm64") =>
      "macos-arm64" -> "508a60fff40974a264b706430d2be98d94ef2a9f125682e9b03289b24fdde394"
    case (os, arch) => sys.error(s"No gcp-codegen $codegenVersion binary for $os ($arch)")
  }
  val asset = s"gcp-codegen-$platform"
  val tag   = s"v$codegenVersion"
  val url   = s"https://github.com/rolang/google-rest-api-codegen/releases/download/$tag/$asset"
  val dir   = file(sys.props("user.home")) / ".cache" / "gcp-codegen" / tag
  val cli   = dir / asset
  val log   = streams.value.log

  def verified(f: File): Boolean =
    f.isFile && HexFormat
      .of()
      .formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(f.toPath))) == sha256

  if (!verified(cli)) {
    log.info(s"Downloading $url")
    IO.createDirectory(dir)
    val tmp = Files.createTempFile(dir.toPath, asset, ".part")
    try {
      sbt.io.Using.urlInputStream(java.net.URI.create(url).toURL) { in =>
        IO.transfer(in, tmp.toFile)
      }
      if (!verified(tmp.toFile)) sys.error(s"SHA-256 mismatch for $url")
      Files.move(tmp, cli.toPath, StandardCopyOption.ATOMIC_MOVE)
    } finally Files.deleteIfExists(tmp)
  }
  if (!cli.canExecute && !cli.setExecutable(true)) sys.error(s"Cannot make $cli executable")
  cli
}

def codegenTask(
  apiName: String,
  apiVersion: String,
  httpSource: String,
  jsonCodec: String,
  arrayType: String,
) = Def.task[Seq[File]] {
  Def.uncached {
    val logger        = streams.value.log
    val cli           = (LocalRootProject / codegenCli).value
    val rootDir       = (LocalRootProject / baseDirectory).value
    val spec          = rootDir / "codegen" / "src" / "main" / "resources" / s"${apiName}_$apiVersion.json"
    val outDir        = (Compile / sourceManaged).value / "gcp-codegen"
    val targetBasePkg = s"${organization.value}.gcp.$apiName.$apiVersion"

    IO.delete(outDir)
    val cmd = Seq(
      cli.getAbsolutePath,
      s"-out-dir=$outDir",
      s"-out-pkg=$targetBasePkg",
      s"-specs=$spec",
      s"-http-source=$httpSource",
      s"-json-codec=$jsonCodec",
      s"-array-type=$arrayType",
      "-jsoniter-json-type=_root_.com.anymindgroup.jsoniter.Json",
    )
    if ((cmd ! ProcessLogger(i => logger.debug(i), e => logger.error(e))) != 0)
      sys.error(s"Failed to generate $apiName $apiVersion from $spec")
    val files = (outDir ** "*.scala").get()
    if (files.isEmpty) sys.error(s"No Scala sources generated for $apiName $apiVersion")
    logger.info(s"Generated ${files.length} files for $apiName $apiVersion")
    files
  }
}

// zio-sbt-ecosystem's built-in `lint` command also runs `scalafix --check`, which this project no longer uses
// (import organization is handled by scalafmt instead). Override it to only run the scalafmt checks.
lazy val lintCommand: Command =
  Command.command(
    "lint",
    "Verifies that all source files are properly formatted.",
    "Verifies that all source files are properly formatted.",
  ) { state =>
    List(
      "set welcomeBannerEnabled := false",
      "enableStrictCompile",
      "+scalafmtSbtCheck",
      "+scalafmtCheckAll",
      "disableStrictCompile",
    ) ::: state
  }

lazy val root =
  (project in file("."))
    .settings(commands := commands.value.filterNot(_.nameOption.contains("lint")) :+ lintCommand)
    .aggregate(
      zioGcpAuth.jvm,
      zioGcpAuth.native,
      zioGcpStorage.jvm,
      zioGcpStorage.native,
      zioGcpSheets.jvm,
      zioGcpSheets.native,
      zioGcpAiplatform.jvm,
      zioGcpAiplatform.native,
      zioPubsub.jvm,
      zioPubsub.native,
      zioPubsubHttp.jvm,
      zioPubsubHttp.native,
      zioPubsubSerdeZioSchema.jvm,
      zioPubsubSerdeZioSchema.native,
      zioPubsubGoogle,
      zioPubsubGrpc,
      zioPubsubTestkit.jvm,
      zioPubsubTestkit.native,
      tests.jvm,
      tests.native,
    )
    .aggregate(gcpClientsProjects *)
    .settings(commonSettings)
    .settings(noPublishSettings)

lazy val zioGcpAuth = crossProject(JVMPlatform, NativePlatform)
  .in(file("zio-gcp-auth"))
  .settings(moduleName := "zio-gcp-auth")
  .settings(commonSettings)
  .settings(
    scalacOptions --= List("-Wunused:nowarn"),
    libraryDependencies ++= Seq(
      "dev.zio"                               %% "zio"                   % zioVersion.value,
      "com.softwaremill.sttp.client4"         %% "core"                  % sttpClient4Version,
      "com.softwaremill.sttp.client4"         %% "zio"                   % sttpClient4Version,
      "com.github.plokhotnyuk.jsoniter-scala" %% "jsoniter-scala-core"   % jsoniterVersion,
      "com.github.plokhotnyuk.jsoniter-scala" %% "jsoniter-scala-macros" % jsoniterVersion  % "compile-internal",
      "dev.zio"                               %% "zio-test"              % zioVersion.value % Test,
      "dev.zio"                               %% "zio-test-sbt"          % zioVersion.value % Test,
    ),
  )
  .nativeSettings(
    nativeConfig ~= { c =>
      c.withLinkingOptions(c.linkingOptions :+ "-lcurl")
    }
  )

lazy val zioGcpStorage = crossProject(JVMPlatform, NativePlatform)
  .in(file("zio-gcp-storage"))
  .settings(moduleName := "zio-gcp-storage")
  .settings(commonSettings)
  .dependsOn(zioGcpAuth)
  .dependsOn(
    gcpClientsCrossProjects
      .filter(_.projects.exists { case (_, p) =>
        Set("zio-gcp-storage-v1", "zio-gcp-iamcredentials-v1").exists(p.id.startsWith(_))
      })
      .map(p => new CrossClasspathDependency(p, p.configuration)) *
  )

lazy val zioGcpSheets = crossProject(JVMPlatform, NativePlatform)
  .in(file("zio-gcp-sheets"))
  .settings(moduleName := "zio-gcp-sheets")
  .settings(commonSettings)
  .dependsOn(zioGcpAuth)
  .dependsOn(
    gcpClientsCrossProjects
      .filter(_.projects.exists { case (_, p) =>
        Set("zio-gcp-sheets-v4").exists(p.id.startsWith(_))
      })
      .map(p => new CrossClasspathDependency(p, p.configuration)) *
  )
  .settings(
    libraryDependencies ++= Seq(
      "com.github.plokhotnyuk.jsoniter-scala" %% "jsoniter-scala-macros" % jsoniterVersion % "compile-internal"
    )
  )

lazy val zioGcpAiplatform = crossProject(JVMPlatform, NativePlatform)
  .in(file("zio-gcp-aiplatform"))
  .settings(moduleName := "zio-gcp-aiplatform")
  .settings(commonSettings)
  .dependsOn(zioGcpAuth)
  .dependsOn(
    gcpClientsCrossProjects
      .filter(_.projects.exists { case (_, p) =>
        Set("zio-gcp-aiplatform-v1").exists(p.id.startsWith(_))
      })
      .map(p => new CrossClasspathDependency(p, p.configuration)) *
  )
  .settings(
    libraryDependencies ++= Seq(
      "dev.zio"                               %% "zio-schema"            % zioSchemaVersion,
      "com.github.plokhotnyuk.jsoniter-scala" %% "jsoniter-scala-macros" % jsoniterVersion  % "compile-internal",
      "dev.zio"                               %% "zio-schema-derivation" % zioSchemaVersion % Test,
      "dev.zio"                               %% "zio-test"              % zioVersion.value % Test,
      "dev.zio"                               %% "zio-test-sbt"          % zioVersion.value % Test,
      "com.github.plokhotnyuk.jsoniter-scala" %% "jsoniter-scala-macros" % jsoniterVersion  % Test,
    )
  )

lazy val examples = crossProject(JVMPlatform, NativePlatform)
  .in(file("examples"))
  .dependsOn(zioGcpAuth, zioGcpStorage, zioGcpSheets, zioGcpAiplatform, zioPubsubHttp)
  .dependsOn(gcpClientsCrossProjects.map(p => new CrossClasspathDependency(p, p.configuration)) *)
  .settings(noPublishSettings)
  .settings(
    scalaVersion := scala3Next,
    Compile / scalacOptions ++= Seq("-source:future"),
    crossScalaVersions := Seq(scala3Next),
    fork               := true,
    libraryDependencies ++= Seq(
      "com.github.plokhotnyuk.jsoniter-scala" %% "jsoniter-scala-macros" % jsoniterVersion % "compile-internal",
      "dev.zio"                               %% "zio-schema-derivation" % zioSchemaVersion,
      "dev.zio"                               %% "zio-json"              % "0.9.1",
    ),
  )
  .jvmConfigure(
    _.dependsOn(zioPubsubGoogle, zioPubsubGrpc)
  )

lazy val tests = crossProject(JVMPlatform, NativePlatform)
  .in(file("tests"))
  .dependsOn(zioGcpAuth, zioGcpStorage, zioGcpSheets, zioPubsubHttp, zioPubsubTestkit)
  .dependsOn(gcpClientsCrossProjects.map(p => new CrossClasspathDependency(p, p.configuration)) *)
  .settings(commonSettings)
  .settings(noPublishSettings)
  .settings(
    scalaVersion := scala3Next,
    libraryDependencies ++= Seq(
      "com.github.plokhotnyuk.jsoniter-scala" %% "jsoniter-scala-macros" % jsoniterVersion  % Test,
      "dev.zio"                               %% "zio-test"              % zioVersion.value % Test,
      "dev.zio"                               %% "zio-test-sbt"          % zioVersion.value % Test,
    ),
  )
  .nativeSettings(
    libraryDependencies ++= Seq(
      "com.github.lolgab" %% "scala-native-crypto" % scalaNativeCryptoVersion % Test
    ),
    nativeConfig ~= { c =>
      c.withLinkingOptions(c.linkingOptions :+ "-lcurl")
    },
  )
  // Netty shared event loops can outlive sbt's test classloader.
  .jvmSettings(Test / fork := true)
  .jvmConfigure(
    _.dependsOn(zioPubsubGoogle, zioPubsubGrpc)
  )

lazy val zioPubsub = crossProject(JVMPlatform, NativePlatform)
  .in(file("zio-pubsub"))
  .settings(moduleName := "zio-pubsub")
  .settings(commonSettings)
  .settings(
    libraryDependencies ++= Seq(
      "dev.zio" %% "zio"         % zioVersion.value,
      "dev.zio" %% "zio-streams" % zioVersion.value,
    )
  )

lazy val zioPubsubHttp = crossProject(JVMPlatform, NativePlatform)
  .in(file("zio-pubsub-http"))
  .settings(moduleName := "zio-pubsub-http")
  .dependsOn(zioPubsub, zioGcpAuth)
  .dependsOn(
    gcpClientsCrossProjects
      .filter(_.projects.exists { case (_, p) =>
        Set("zio-gcp-pubsub-v1").exists(p.id.startsWith(_))
      })
      .map(p => new CrossClasspathDependency(p, p.configuration)) *
  )
  .settings(commonSettings)

val zioSchemaVersion             = "1.9.2"
lazy val zioPubsubSerdeZioSchema = crossProject(JVMPlatform, NativePlatform)
  .in(file("zio-pubsub-serde-zio-schema"))
  .settings(moduleName := "zio-pubsub-serde-zio-schema")
  .dependsOn(zioPubsub)
  .settings(commonSettings)
  .settings(
    libraryDependencies ++= Seq(
      "dev.zio" %% "zio-schema" % zioSchemaVersion
    )
  )

val googleCloudPubsubVersion = "1.164.0"
lazy val zioPubsubGoogle     = (project in file("zio-pubsub-google"))
  .settings(
    moduleName          := "zio-pubsub-google",
    Test / scalaVersion := scala3Next,
  )
  .dependsOn(zioPubsub.jvm)
  .aggregate(zioPubsub.jvm)
  .settings(commonSettings)
  .settings(
    libraryDependencies ++= Seq(
      "com.google.cloud" % "google-cloud-pubsub" % googleCloudPubsubVersion
    )
  )

val grpcVersion        = "1.86.0"
lazy val zioPubsubGrpc = (project in file("zio-pubsub-grpc"))
  .settings(
    moduleName          := "zio-pubsub-grpc",
    Test / scalaVersion := scala3Next,
  )
  .dependsOn(zioPubsub.jvm, zioGcpAuth.jvm)
  .aggregate(zioPubsub.jvm)
  .settings(commonSettings)
  .settings(
    Compile / PB.targets := Seq(
      scalapb.gen(grpc = false, scala3Sources = true) -> (Compile / sourceManaged).value / "scalapb"
    ),
    // Generate only the Pub/Sub definitions and their Google API imports.
    Compile / PB.generate / includeFilter := new SimpleFileFilter(f =>
      f.getParentFile.toPath.endsWith("google/pubsub/v1") ||
      (f.getParentFile.toPath.endsWith("google/api") &&
      Set(
        "annotations.proto",
        "client.proto",
        "field_behavior.proto",
        "resource.proto",
        "http.proto",
        "launch_stage.proto",
      )
        .contains(f.getName))
    ),
    libraryDependencies ++= Seq(
      ("com.google.api.grpc"  % "proto-google-cloud-pubsub-v1" % "1.164.0"                               % "protobuf-src").intransitive(),
      ("com.google.api.grpc"  % "proto-google-common-protos"   % "2.85.0"                                % "protobuf-src").intransitive(),
      "com.thesamet.scalapb" %% "scalapb-runtime"              % scalapb.compiler.Version.scalapbVersion % "protobuf",
      "io.grpc"               % "grpc-api"                     % grpcVersion,
      "io.grpc"               % "grpc-netty-shaded"            % grpcVersion,
    ),
  )

lazy val zioPubsubTestkit =
  crossProject(JVMPlatform, NativePlatform)
    .in(file("zio-pubsub-testkit"))
    .dependsOn(zioPubsub, zioPubsubHttp)
    .settings(moduleName := "zio-pubsub-testkit")
    .settings(commonSettings)
    .settings(
      libraryDependencies ++= Seq(
        "dev.zio" %% "zio-test" % zioVersion.value
      )
    )

lazy val zioPubsubBenchCore = crossProject(JVMPlatform, NativePlatform)
  .in(file("zio-pubsub-bench/test-core"))
  .dependsOn(zioPubsub)
  .settings(commonSettings)
  .settings(noPublishSettings)
  .settings(
    scalaVersion := scala3Next,
    libraryDependencies ++= Seq(
      "dev.zio" %% "zio-logging" % "2.5.3"
    ),
  )

lazy val zioPubsubBenchGoogle = (project in file("zio-pubsub-bench/test-google"))
  .dependsOn(zioPubsubBenchCore.jvm, zioPubsubBenchRuntime.jvm, zioPubsubGoogle)
  .settings(commonSettings)
  .settings(noPublishSettings)
  .settings(
    scalaVersion := scala3Next
  )

lazy val zioPubsubBenchGrpc = (project in file("zio-pubsub-bench/test-grpc"))
  .dependsOn(zioPubsubBenchCore.jvm, zioPubsubBenchRuntime.jvm, zioPubsubGrpc, zioPubsubHttp.jvm)
  .settings(commonSettings)
  .settings(noPublishSettings)
  .settings(
    scalaVersion := scala3Next
  )

lazy val zioPubsubBenchRuntime = crossProject(JVMPlatform, NativePlatform)
  .in(file("zio-pubsub-bench/test-runtime"))
  .settings(commonSettings)
  .settings(noPublishSettings)
  .settings(
    libraryDependencies ++= Seq(
      "dev.zio" %% "zio" % _zioVersion
    ),
    scalaVersion := scala3Next,
  )

lazy val zioPubsubBenchHttp = crossProject(JVMPlatform, NativePlatform)
  .in(file("zio-pubsub-bench/test-http"))
  .dependsOn(zioPubsubBenchCore, zioPubsubBenchRuntime, zioPubsubHttp)
  .settings(commonSettings)
  .settings(noPublishSettings)
  .settings(
    scalaVersion := scala3Next
  )
  .nativeSettings(
    nativeConfig ~= { c =>
      c.withLinkingOptions(c.linkingOptions :+ "-lcurl").withMultithreading(true)
    }
  )
