import com.android.build.api.dsl.ApplicationExtension
import com.android.build.gradle.tasks.PackageAndroidArtifact
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.Properties

plugins {
    alias(libs.plugins.application)
    alias(libs.plugins.nav.safeargs)
}

val pattern: DateTimeFormatter? = DateTimeFormatter.ofPattern("yyMMdd_HHmm")
// 版本号：默认取构建时刻；可用 TT_VERSION_NAME 环境变量固定，
// 让 hostc 二进制的 buildTag 与 APK versionName 来自同一时间戳、严格一致。
val now: String? = System.getenv("TT_VERSION_NAME")?.takeIf { it.isNotBlank() }
    ?: LocalDateTime.now().format(pattern)

// 签名信息从根目录 local.properties 读取（不入库），示例：
// tt.storePassword=xxx
// tt.keyAlias=ttkey
// tt.keyPassword=xxx
val localProps = Properties().apply {
    val f = rootProject.file("local.properties")
    if (f.exists()) f.inputStream().use { load(it) }
}

// 共存包模式：local.properties 设 tt.idSuffix=.coexist 时启用（包名/应用名/versionName 均带标记）
val coexistSuffix: String = (localProps.getProperty("tt.idSuffix") ?: "").takeIf { it.startsWith(".") } ?: ""

// 单任务 APK 模式：local.properties 设 tt.singleTask=true 时启用。
// 内嵌任务资产位于 assets/single_task/（task.txt 分享码、id.txt 任务ID、name.txt 应用名），
// 启动入口切换为 SingleTaskActivity：点击图标直接运行任务，包名固定 top.bogey.touch_tool.task
val singleTask: Boolean = (localProps.getProperty("tt.singleTask") ?: "false").toBoolean()
val singleTaskName: String = if (singleTask) {
    val nameFile = file("src/main/assets/single_task/name.txt")
    nameFile.takeIf { it.exists() }?.readText()?.trim().takeUnless { it.isNullOrEmpty() } ?: "单任务"
} else ""

// 单任务模式需要把 LAUNCHER 入口从 MainActivity 换成 SingleTaskActivity，
// 通过配置期生成衍生 manifest 实现（原 manifest 不动，普通构建不受影响）
fun generateSingleTaskManifest(): File {
    val src = file("src/main/AndroidManifest.xml").readText()
    val withoutLauncher = src.replace(Regex("[ \\t]*<category android:name=\"android.intent.category.LAUNCHER\" */>\\s*"), "")
    val launcher = """
            <activity
                android:name=".ui.SingleTaskActivity"
                android:exported="true"
                android:label="@string/app_name"
                android:theme="@style/Theme.TouchTool.DayNight">
                <intent-filter>
                    <action android:name="android.intent.action.MAIN" />
                    <category android:name="android.intent.category.LAUNCHER" />
                </intent-filter>
            </activity>
    """.trimIndent()
    val out = withoutLauncher.replace("</application>", "$launcher\n    </application>")
    val generated = File(projectDir, "build/generated/single-task-manifest.xml")
    generated.parentFile.mkdirs()
    generated.writeText(out)
    return generated
}

configure<ApplicationExtension> {
    namespace = "top.bogey.touch_tool"
    compileSdk = 37
    ndkVersion = common.versions.ndkVersion.get()
    buildToolsVersion = common.versions.buildToolsVersion.get()

    defaultConfig {
        applicationId = if (singleTask) "top.bogey.touch_tool.task" else "top.bogey.touch_tool.x$coexistSuffix"
        minSdk = common.versions.minSdk.get().toInt()
        targetSdk = common.versions.targetSdk.get().toInt()
        // 版本号自动化：
        //   versionCode = 构建日期(yyyyMMdd) * 10 + 当日序号（默认 0，可用 local.properties 的 tt.buildNo 指定 0~9）
        //   旧方案直接取 yyyyMMdd，同一天出第二个包时 versionCode 相同，
        //   设备上"覆盖安装"会因版本未升而被拒；乘 10 后每天留 10 个号的余量。
        //   注意：*10 后到 2099 年仍在上限 2100000000 之内。
        versionCode = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd")).toInt() * 10 +
                ((localProps.getProperty("tt.buildNo") ?: "0").toIntOrNull()?.coerceIn(0, 999) ?: 0)
        versionName = now + (if (singleTask) "-task" else if (coexistSuffix.isNotEmpty()) "-coexist" else "")

        @Suppress("UnstableApiUsage")
        externalNativeBuild {
            cmake {
                cppFlags += listOf("-std=c++20", "-Wno-format")
                arguments += listOf("-DANDROID_STL=c++_shared")
            }
        }

        ndk {
            abiFilters.add("arm64-v8a")
        }
    }

    // 单任务模式：入口 manifest 换成生成的单任务版（LAUNCHER 指向 SingleTaskActivity）
    if (singleTask) {
        sourceSets.getByName("main") {
            @Suppress("UnstableApiUsage")
            manifest.srcFile(generateSingleTaskManifest())
        }
    }

    signingConfigs {
        create("localRelease") {
            val ks = rootProject.file("tt-release.keystore")
            val sp = localProps.getProperty("tt.storePassword", "")
            val kp = localProps.getProperty("tt.keyPassword", "")
            if (ks.exists() && sp.isNotEmpty() && kp.isNotEmpty()) {
                storeFile = ks
                storePassword = sp
                keyAlias = localProps.getProperty("tt.keyAlias", "ttkey")
                keyPassword = kp
            }
        }
    }

    buildTypes {

        debug {
            isMinifyEnabled = false
            applicationIdSuffix = ".debug"
            resValue("string", "app_name", "点击助手Debug")
        }

        release {
            isMinifyEnabled = false
            resValue("string", "app_name", when {
                singleTask -> singleTaskName
                coexistSuffix.isNotEmpty() -> "点击助手B·共存"
                else -> "点击助手B"
            })
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            if (rootProject.file("tt-release.keystore").exists()) {
                signingConfig = signingConfigs.getByName("localRelease")
            }
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_21
        targetCompatibility = JavaVersion.VERSION_21
    }


    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = common.versions.cmakeVersion.get()
        }
    }

    buildFeatures {
        viewBinding = true
        aidl = true
        resValues = true
    }

    // 远程控制依赖可直接执行的 native 程序（libremote_shell.so 启动 shell 引擎、libtsnet.so 运行 Tailscale 辅助进程），
    // 必须把 jniLibs 解压到磁盘，否则 nativeLibraryDir 下找不到这些文件。
    packaging {
        jniLibs.useLegacyPackaging = true
        jniLibs.keepDebugSymbols += "**/libhostc.so"
    }
}

tasks.withType<PackageAndroidArtifact>().configureEach {
    if (name.contains("release", true)) {
        doLast {
            val dir = outputDirectory.get().asFile
            val apk = dir.listFiles()?.firstOrNull { it.extension == "apk" } ?: return@doLast

            val target = File(dir, (if (singleTask) singleTaskName else "点击助手") + "_${now}.APK")
            apk.copyTo(target, true)
        }
    }
}

dependencies {

    implementation(project(":ddremote"))
    implementation(project(":ddcontroller"))
    implementation(libs.appcompat)
    implementation(libs.material)

    implementation(libs.nav.fragment)
    implementation(libs.nav.ui)

    implementation(libs.flexbox)

    implementation(libs.mmkv)
    implementation(libs.gson)
    implementation(libs.shizuku.api)
    implementation(libs.shizuku.provider)
    implementation("androidx.work:work-runtime:2.9.1")

    implementation(libs.exp4j)
    implementation(libs.zxinglite)
    implementation(libs.tinypinyin)
    implementation(libs.hiddenapibypass)

    implementation("org.mozilla:rhino:1.7.14")
    implementation("org.apache.commons:commons-compress:1.26.2")

    implementation(libs.litert)

    // 纯 JVM 单测：存档兼容性、变量插值、分享码往返等不需要 Android 运行时的逻辑
    testImplementation("junit:junit:4.13.2")
}

// InputEvent.setDisplayId 反射是副屏触摸注入的核心手段（Shizuku 服务进程内运行，MIUI 真机未受限；lint 按 targetSdk 36 误报 BlockedPrivateApi）
android {
    lint {
        disable += "BlockedPrivateApi"
        // app_name 由 buildTypes 的 resValue 生成默认文案，中文文案放在 values-zh，lint 看不到默认资源
        disable += "ExtraTranslation"
    }
}
