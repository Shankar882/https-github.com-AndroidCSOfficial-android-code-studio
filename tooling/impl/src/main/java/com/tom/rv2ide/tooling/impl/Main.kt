/*
 *  This file is part of AndroidCodeStudio.
 *
 *  AndroidCodeStudio is free software: you can redistribute it and/or modify
 *  it under the terms of the GNU General Public License as published by
 *  the Free Software Foundation, either version 3 of the License, or
 *  (at your option) any later version.
 *
 *  AndroidCodeStudio is distributed in the hope that it will be useful,
 *  but WITHOUT ANY WARRANTY; without even the implied warranty of
 *  MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 *  GNU General Public License for more details.
 *
 *  You should have received a copy of the GNU General Public License
 *   along with AndroidCodeStudio.  If not, see <https://www.gnu.org/licenses/>.
 */
package com.tom.rv2ide.tooling.impl

/*
 * Rework by:
 * @Author Mohammed-baqer-null @ https://github.com/Mohammed-baqer-null
 * Original file: Main.java.orig
 */

import com.tom.rv2ide.logging.JvmStdErrAppender
import com.tom.rv2ide.tooling.api.IToolingApiClient
import com.tom.rv2ide.tooling.api.util.ToolingApiLauncher
import com.tom.rv2ide.tooling.impl.internal.ProjectImpl
import com.tom.rv2ide.tooling.impl.progress.ForwardingProgressListener
import java.io.ByteArrayInputStream
import java.io.File
import java.nio.charset.StandardCharsets
import java.util.Locale
import java.util.Properties
import java.util.concurrent.CancellationException
import java.util.concurrent.ExecutionException
import java.util.concurrent.Future
import org.gradle.tooling.ConfigurableLauncher
import org.gradle.tooling.events.OperationType
import org.slf4j.Logger
import org.slf4j.LoggerFactory

object Main {

  private val LOG: Logger = LoggerFactory.getLogger(Main::class.java)

  @Volatile var client: IToolingApiClient? = null

  @Volatile var future: Future<Void?>? = null

  @Volatile var activeProjectDir: File? = null

  @JvmStatic
  fun main(args: Array<String>) {
    // disable the JVM std.err appender
    System.setProperty(JvmStdErrAppender.PROP_JVM_STDERR_APPENDER_ENABLED, "false")

    // Align OpenJDK user.home and tmpdir with Termux/IDE env instead of getpwuid or /tmp fallbacks
    System.getenv("HOME")?.takeIf { it.isNotBlank() }?.let { System.setProperty("user.home", it) }
    System.getenv("TMPDIR")?.takeIf { it.isNotBlank() }?.let {
      System.setProperty("java.io.tmpdir", it)
    }

    // Force encoding/locale as early as possible in this JVM
    System.setProperty("file.encoding", "UTF-8")
    System.setProperty("sun.jnu.encoding", "UTF-8")
    System.setProperty("user.language", "en")
    System.setProperty("user.country", "US")
    System.setProperty("user.region", "US")
    try {
      Locale.setDefault(Locale.forLanguageTag("en-US"))
    } catch (ignored: Throwable) {
      // ignore
    }

    LOG.debug("Starting Tooling API server...")
    val project = ProjectImpl()
    val server = ToolingApiServerImpl(project)
    val launcher = ToolingApiLauncher.newServerLauncher(server, project, System.`in`, System.out)
    future = launcher.startListening()
    client = launcher.remoteProxy as IToolingApiClient
    server.connect(client!!)

    LOG.debug("Server started. Will run until shutdown message is received...")
    LOG.debug("Running on Java version: {}", System.getProperty("java.version", "<unknown>"))

    try {
      future?.get()
    } catch (cancellation: CancellationException) {
      // ignored
    } catch (e: InterruptedException) {
      LOG.error("An error occurred while waiting for shutdown message", e)
      // set the interrupt flag back
      Thread.currentThread().interrupt()
    } catch (e: ExecutionException) {
      LOG.error("An error occurred while waiting for shutdown message", e)
    } finally {
      // Cleanup should be performed in ToolingApiServerImpl.shutdown()
      // this is to make sure that the daemons are stopped in case the client doesn't call
      // shutdown()
      try {
        if (server.isInitialized || server.isConnected) {
          LOG.warn("Connection to tooling server closed without shutting it down!")
          server.shutdown().get()
        }
      } catch (e: InterruptedException) {
        LOG.error("An error occurred while shutting down tooling API server", e)
        Thread.currentThread().interrupt()
      } catch (e: ExecutionException) {
        LOG.error("An error occurred while shutting down tooling API server", e)
      } finally {
        future = null
        client = null
        LOG.info("Tooling API server shutdown complete")
      }
    }
  }

  fun checkGradleWrapper() {
    client?.let {
      LOG.info("Checking gradle wrapper availability...")
      try {
        val availability = it.checkGradleWrapperAvailability().get()
        if (!availability.isAvailable) {
          LOG.warn(
              "Gradle wrapper is not available." +
                  " Client might have failed to ensure availability." +
                  " Build might fail."
          )
        } else {
          LOG.info("Gradle wrapper is available")
        }
      } catch (e: Throwable) {
        LOG.warn("Unable to get Gradle wrapper availability from client", e)
      }
    }
  }

  @Suppress("NewApi")
  fun finalizeLauncher(launcher: ConfigurableLauncher<*>) {
    val out = LoggingOutputStream()
    launcher.setStandardError(out)
    launcher.setStandardOutput(out)
    launcher.setStandardInput(ByteArrayInputStream("NoOp".toByteArray(StandardCharsets.UTF_8)))

    val env = buildDaemonEnvironment()
    val jvmArgs = buildDaemonJvmArguments(activeProjectDir, env)
    launcher.setJvmArguments(*jvmArgs.toTypedArray())

    // Inject proxy if server started one and exposed its port
    var proxyPort: String? = System.getenv("ANDROIDIDE_PROXY_PORT")
    if (proxyPort == null || proxyPort.isBlank()) {
      proxyPort = System.getProperty("ANDROIDIDE_PROXY_PORT")
    }
    if (!proxyPort.isNullOrBlank()) {
      env["systemProp.http.proxyHost"] = "127.0.0.1"
      env["systemProp.http.proxyPort"] = proxyPort
      env["systemProp.https.proxyHost"] = "127.0.0.1"
      env["systemProp.https.proxyPort"] = proxyPort
      env["systemProp.java.net.useSystemProxies"] = "false"

      // Passing them as JVM args to ensure the daemon picks them up early
      launcher.addArguments(
          "-Dhttp.proxyHost=127.0.0.1",
          "-Dhttp.proxyPort=$proxyPort",
          "-Dhttps.proxyHost=127.0.0.1",
          "-Dhttps.proxyPort=$proxyPort",
          "-Djava.net.useSystemProxies=false",
      )
    }
    launcher.setEnvironmentVariables(env)

    launcher.addProgressListener(ForwardingProgressListener(), progressUpdateTypes())

    client?.let { c ->
      try {
        val args = c.getBuildArguments().get()
        // Filter out null and blank items
        val filteredArgs = args.filter { it != null && it.isNotBlank() }
        launcher.addArguments(filteredArgs)
      } catch (e: Throwable) {
        LOG.error("Unable to get build arguments from tooling client", e)
      }
    }
  }

  private fun buildDaemonEnvironment(): MutableMap<String, String> {
    // Preserve Termux/IDE env (ANDROID_HOME, GRADLE_USER_HOME, HOME, TMPDIR, PATH, JAVA_HOME)
    val env: MutableMap<String, String> = HashMap<String, String>(System.getenv())

    val home = env["HOME"]?.takeIf { it.isNotBlank() }
    if (home != null && env["GRADLE_USER_HOME"].isNullOrBlank()) {
      env["GRADLE_USER_HOME"] = File(home, ".gradle").absolutePath
    }

    val androidHome = env["ANDROID_HOME"]?.takeIf { it.isNotBlank() }
    val androidSdkRoot = env["ANDROID_SDK_ROOT"]?.takeIf { it.isNotBlank() }
    if (androidHome != null && androidSdkRoot == null) {
      env["ANDROID_SDK_ROOT"] = androidHome
    } else if (androidSdkRoot != null && androidHome == null) {
      env["ANDROID_HOME"] = androidSdkRoot
    }

    env["JAVA_TOOL_OPTIONS"] =
        mergeJvmOptString(
            env["JAVA_TOOL_OPTIONS"],
            listOf(
                "-Dfile.encoding=UTF-8",
                "-Dsun.jnu.encoding=UTF-8",
                "-Duser.language=en",
                "-Duser.country=US",
            ),
        )
    env["GRADLE_OPTS"] =
        mergeJvmOptString(
            env["GRADLE_OPTS"],
            listOf("-Dfile.encoding=UTF-8", "-Dsun.jnu.encoding=UTF-8"),
        )
    env["LANG"] = env["LANG"]?.takeIf { it.isNotBlank() } ?: "en_US.UTF-8"
    env["LC_ALL"] = env["LC_ALL"]?.takeIf { it.isNotBlank() } ?: "en_US.UTF-8"
    return env
  }

  private fun buildDaemonJvmArguments(projectDir: File?, env: Map<String, String>): List<String> {
    // setJvmArguments overrides gradle.properties, so merge org.gradle.jvmargs explicitly
    val args = ArrayList<String>()
    val configured = readConfiguredGradleJvmArgs(projectDir, env)
    if (!configured.isNullOrBlank()) {
      args.addAll(splitJvmArgs(configured))
    }

    val required =
        mutableListOf(
            "-Dfile.encoding=UTF-8",
            "-Dsun.jnu.encoding=UTF-8",
            "-Duser.language=en",
            "-Duser.country=US",
            "-Dsun.stdout.encoding=UTF-8",
            "-Dsun.stderr.encoding=UTF-8",
            "-Dnative.encoding=UTF-8",
            "-Dorg.gradle.daemon.idletimeout=10800000",
        )
    env["HOME"]?.takeIf { it.isNotBlank() }?.let { required.add("-Duser.home=$it") }
    env["TMPDIR"]?.takeIf { it.isNotBlank() }?.let { required.add("-Djava.io.tmpdir=$it") }

    appendMissingJvmArgs(args, args, required)
    return args
  }

  private fun readConfiguredGradleJvmArgs(projectDir: File?, env: Map<String, String>): String? {
    val candidates = ArrayList<File>(2)
    if (projectDir != null) {
      candidates.add(File(projectDir, "gradle.properties"))
    }
    val gradleUserHome =
        env["GRADLE_USER_HOME"]?.takeIf { it.isNotBlank() }
            ?: env["HOME"]?.takeIf { it.isNotBlank() }?.let { File(it, ".gradle").absolutePath }
    if (gradleUserHome != null) {
      candidates.add(File(gradleUserHome, "gradle.properties"))
    }
    for (file in candidates) {
      if (!file.isFile) continue
      try {
        val props = Properties()
        file.inputStream().use { props.load(it) }
        val jvmArgs = props.getProperty("org.gradle.jvmargs")?.trim()
        if (!jvmArgs.isNullOrEmpty()) {
          return jvmArgs
        }
      } catch (_: Throwable) {}
    }
    return null
  }

  private fun mergeJvmOptString(existing: String?, required: List<String>): String {
    val trimmed = existing?.trim().orEmpty()
    val parsed: List<String> = if (trimmed.isEmpty()) emptyList() else splitJvmArgs(trimmed)
    val missing = ArrayList<String>()
    appendMissingJvmArgs(missing, parsed, required)
    if (trimmed.isEmpty()) return missing.joinToString(" ")
    if (missing.isEmpty()) return trimmed
    return "$trimmed ${missing.joinToString(" ")}"
  }

  private fun appendMissingJvmArgs(
      target: MutableList<String>,
      existing: List<String>,
      required: List<String>,
  ) {
    for (arg in required) {
      val keyPrefix =
          if (arg.startsWith("-D") && arg.contains('=')) arg.substringBefore('=') + "=" else null
      val alreadyPresent =
          existing.any { it == arg || (keyPrefix != null && it.startsWith(keyPrefix)) }
      if (!alreadyPresent) {
        target.add(arg)
      }
    }
  }

  private fun splitJvmArgs(raw: String): MutableList<String> {
    val result = ArrayList<String>()
    val current = StringBuilder()
    var quoteChar: Char? = null
    for (ch in raw) {
      when {
        quoteChar != null -> {
          if (ch == quoteChar) quoteChar = null else current.append(ch)
        }
        ch == '"' || ch == '\'' -> quoteChar = ch
        ch.isWhitespace() -> {
          if (current.isNotEmpty()) {
            result.add(current.toString())
            current.setLength(0)
          }
        }
        else -> current.append(ch)
      }
    }
    if (current.isNotEmpty()) {
      result.add(current.toString())
    }
    return result
  }

  fun progressUpdateTypes(): Set<OperationType> {
    val types = HashSet<OperationType>()
    // AndroidIDE currently does not handle any other type of events
    types.add(OperationType.TASK)
    types.add(OperationType.PROJECT_CONFIGURATION)
    return types
  }
}
