import com.android.build.api.dsl.ApplicationExtension
import org.gradle.api.artifacts.VersionCatalogsExtension

/**
 * Marks the module as a classic Xposed module (de.robv.android.xposed, `assets/xposed_init`,
 * `xposedmodule` manifest metadata).
 */
val libs = extensions.getByType<VersionCatalogsExtension>().named("libs")
val legacyProguardRules = rootProject.file("build-logic/proguard/xposed-legacy.pro")

dependencies {
    add("compileOnly", libs.findLibrary("legacy-xposed-api").get())
}

pluginManager.withPlugin("com.android.application") {
    extensions.configure<ApplicationExtension> {
        buildTypes {
            release {
                proguardFiles(legacyProguardRules)
            }
        }
    }
}
