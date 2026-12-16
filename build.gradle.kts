import org.jetbrains.intellij.platform.gradle.TestFrameworkType

plugins {
    id("java")
    id("org.jetbrains.kotlin.jvm") version "2.4.0"
    id("org.jetbrains.intellij.platform") version "2.18.1"
}

group = "com.jmanc3"
version = "1.1.0"

repositories {
    mavenCentral()
    intellijPlatform {
        defaultRepositories()
    }
}

dependencies {
    intellijPlatform {
        val localPlatformPath = providers.gradleProperty("localPlatformPath")
        if (localPlatformPath.isPresent) {
            local(localPlatformPath)
        } else {
            intellijIdea(providers.gradleProperty("platformVersion"))
        }
        testFramework(TestFrameworkType.Platform)
    }
    testImplementation("junit:junit:4.13.2")
}

kotlin {
    jvmToolchain(25)
}

tasks.test {
    // Load only this plugin and its dependencies in the test IDE.
    systemProperty("idea.load.plugins.id", "KakouneBrain")
}

tasks.check {
    dependsOn("verifyPluginProjectConfiguration", "verifyPluginStructure")
}

intellijPlatform {
    pluginConfiguration {
        changeNotes = """
            <h3>1.1.0</h3>
            <ul>
              <li>Implemented a native Kakoune editing engine in Kotlin/Java with no external <code>kak</code> binary required, using inclusive <code>(anchor, cursor)</code> selections, multi-selection operations, Kakoune-style regex matching, counts, and static/history/dynamic registers.</li>
              <li>Added non-focus-stealing inline prompt and status overlays with live incremental preview, history navigation, and line editing for search, regex selection/filtering, external shell commands (<code>|</code>, <code>!</code>, <code>$</code>), custom objects, and <code>:</code> commands (<code>:w</code>, <code>:wa</code>, <code>:q</code>, <code>:wq</code>, <code>:bn</code>, <code>:bp</code>, <code>:e</code>, <code>:echo</code>, <code>:reg</code>).</li>
              <li>Expanded modal support with Goto (<code>g</code>/<code>G</code>), View (<code>v</code>/<code>V</code>), Object (including nested and custom delimiters), Combine (<code>&lt;a-z&gt;</code>/<code>&lt;a-Z&gt;</code>), Register, User (<code>&lt;space&gt;</code>), and one-shot Normal (<code>&lt;a-;&gt;</code>) modes, plus selection history, marks, jump list, and repeat (<code>.</code>, <code>&lt;a-.&gt;</code>).</li>
              <li>Reworked macros (<code>Q</code>/<code>q</code>) to record and replay pure keystrokes—including standard editor actions, prompts, and accepted code-completion text—across <code>@</code> and <code>a</code>–<code>z</code> with counts and recursion checks.</li>
              <li>Updated previously conflicting shortcuts to follow upstream Kakoune conventions (while preserving the <code>jk</code> insert-mode exit chord and idle Normal-mode <code>Ctrl+C</code>/<code>Ctrl+V</code> clipboard behavior).</li>
              <li>Updated README documentation and added behavioral, selector, and macro playback tests.</li>
            </ul>
            <h3>1.0.8</h3>
            <ul>
              <li>Added a status bar icon and a Tools menu action to enable/disable KakouneBrain without restarting the IDE.</li>
            </ul>
        """.trimIndent()
        ideaVersion {
            sinceBuild = "262"
            untilBuild = provider { null }
        }
    }
    signing {
        certificateChain = providers.environmentVariable("CERTIFICATE_CHAIN")
        privateKey = providers.environmentVariable("PRIVATE_KEY")
        password = providers.environmentVariable("PRIVATE_KEY_PASSWORD")
    }
    publishing {
        token = providers.environmentVariable("PUBLISH_TOKEN")
    }
    pluginVerification {
        ides {
            current()
        }
    }
}
