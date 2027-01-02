import scala.annotation.tailrec
import scala.collection.mutable.ListBuffer
import scala.sys.process._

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

val codegenVersion = "0.0.16"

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
        url("https://github.com/AnyMindGroup/zio-gcp"),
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

lazy val cliBinFile: File = {
  val binTarget = new File("codegen/target/bin")

  def normalise(s: String) = s.toLowerCase.replaceAll("[^a-z0-9]+", "")
  val props                = sys.props.toMap
  val os                   = normalise(props.getOrElse("os.name", "")) match {
    case p if p.startsWith("linux")                         => "linux"
    case p if p.startsWith("windows")                       => "windows"
    case p if p.startsWith("osx") || p.startsWith("macosx") => "macosx"
    case _                                                  => "unknown"
  }

  val arch = (
    normalise(props.getOrElse("os.arch", "")),
    props.getOrElse("sun.arch.data.model", "64"),
  ) match {
    case ("amd64" | "x64" | "x8664" | "x86", bits) => s"x86_${bits}"
    case ("aarch64" | "arm64", bits)               => s"aarch$bits"
    case _                                         => "unknown"
  }

  binTarget / "bin" / s"gcp-codegen-$arch-$os"
}

lazy val buildCodegenBin = taskKey[File]("")
LocalRootProject / buildCodegenBin := Def.uncached {
  val built = (codegen / Compile / nativeLinkReleaseFast).value
  IO.copyFile(fileConverter.value.toPath(built).toFile, cliBinFile)
  cliBinFile
}

def codegenTask(
  apiName: String,
  apiVersion: String,
  httpSource: String,
  jsonCodec: String,
  arrayType: String,
) = Def.task[Seq[File]] {
  val logger        = streams.value.log
  val codegenBin    = (LocalRootProject / buildCodegenBin).value
  val outDir        = (Compile / sourceManaged).value
  val targetBasePkg = s"${organization.value}.gcp.$apiName.$apiVersion"
  val outPkgDir     = outDir / targetBasePkg.split('.').mkString(java.io.File.separator)

  @tailrec
  def listFilesRec(dir: List[File], res: List[File]): List[File] =
    dir match {
      case x :: xs =>
        val (dirs, files) = IO.listFiles(x).toList.partition(_.isDirectory())
        listFilesRec(dirs ::: xs, files ::: res)
      case Nil => res
    }

  if (outPkgDir.exists() && outPkgDir.listFiles().nonEmpty) {
    logger.info(s"Skipping code generation. $apiName client sources found in ${outPkgDir.getPath()}.")
    listFilesRec(List(outPkgDir), Nil)
  } else {
    import sys.process.*

    logger.info(s"Generating Google client sources")

    val cmd = List(
      s"${codegenBin.getPath()}",
      s"-out-dir=$outDir",
      s"-out-pkg=$targetBasePkg",
      s"-specs=codegen/src/main/resources/${apiName}_${apiVersion}.json",
      s"-http-source=$httpSource",
      s"-json-codec=$jsonCodec",
      s"-array-type=$arrayType",
      s"-jsoniter-json-type=_root_.com.anymindgroup.jsoniter.Json",
    ).mkString(" ")

    // The codegen binary (Scala Native) occasionally fails under heavy CPU load, e.g. while sbt compiles
    // other modules in parallel: mostly with a segfault in the GC (exit code 139), but also with spurious
    // I/O errors such as AccessDeniedException. Generation is deterministic, so retry a limited number of times.
    val maxAttempts = 3
    @tailrec
    def generate(attempt: Int): Unit = {
      val errs = ListBuffer.empty[String]
      cmd ! ProcessLogger(i => logger.debug(i), e => errs += e) match {
        case 0                          => ()
        case c if attempt < maxAttempts =>
          logger.warn(
            s"Code generation for $apiName $apiVersion failed with exit code $c (attempt $attempt/$maxAttempts), retrying:\n${errs.mkString("\n")}"
          )
          IO.delete(outPkgDir)
          generate(attempt + 1)
        case _ => throw new InterruptedException(s"Failure on code generation:\n${errs.mkString("\n")}")
      }
    }
    generate(1)

    val files = listFilesRec(List(outPkgDir), Nil)
    logger.success(s"Generated ${files.length} files in ${outPkgDir.getPath()}")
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

lazy val codegen = (project in file("codegen"))
  .settings(
    scalaVersion := scala3Next,
    libraryDependencies ++= Seq(
      "dev.rolang" %% "gcp-codegen-cli" % codegenVersion
    ),
  )
  .enablePlugins(ScalaNativePlugin)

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

val grpcVersion        = "1.85.1"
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
