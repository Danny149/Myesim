package im.angry.openeuicc.build

import com.android.build.api.dsl.ApplicationDefaultConfig
import com.android.build.api.dsl.ApplicationExtension
import org.gradle.api.Plugin
import org.gradle.api.Project
import org.gradle.kotlin.dsl.configure
import org.gradle.kotlin.dsl.create
import java.util.Properties

open class KeystorePropertiesExtension {
    var keyAliasField: String = "keyAlias"
    var keyPasswordField: String = "keyPassword"
}

open class MagiskModuleExtension {
    var moduleId: String = "openeuicc"
    var moduleName: String = "OpenEUICC"
    var moduleAuthor: String = "Myesim"
    var moduleDescription: String = "OpenEUICC"
    var supportUrl: String = ""
}

fun ApplicationDefaultConfig.emitAssetStatements(vararg sites: String) {
    val json = sites.joinToString(prefix = "[", postfix = "]") { site ->
        """{"include":"$site/.well-known/assetlinks.json"}"""
    }
    resValue("string", "asset_statements", json)
}

class VersioningPlugin : Plugin<Project> {
    override fun apply(target: Project) {
        target.extensions.configure<ApplicationExtension> {
            defaultConfig {
                versionCode = 101
                versionName = "1.0.1"
            }
        }
    }
}

class SigningPlugin : Plugin<Project> {
    override fun apply(target: Project) {
        val ext = target.extensions.create<KeystorePropertiesExtension>("keystoreProperties")
        target.afterEvaluate {
            val propsFile = target.rootProject.file("keystore.properties")
            if (!propsFile.exists()) return@afterEvaluate
            val props = Properties().apply { propsFile.inputStream().use { load(it) } }
            val storeFileProp = props.getProperty("storeFile") ?: return@afterEvaluate
            target.extensions.configure<ApplicationExtension> {
                signingConfigs {
                    create("release") {
                        storeFile = target.rootProject.file(storeFileProp)
                        storePassword = props.getProperty("storePassword")
                        keyAlias = props.getProperty(ext.keyAliasField)
                        keyPassword = props.getProperty(ext.keyPasswordField)
                    }
                }
                buildTypes {
                    getByName("release") {
                        signingConfig = signingConfigs.getByName("release")
                    }
                }
            }
        }
    }
}

class TokenizedVersionPlugin : Plugin<Project> {
    override fun apply(target: Project) {
        target.extensions.configure<ApplicationExtension> {
            defaultConfig {
                buildConfigField("String", "TOKENIZED_VERSION", "\"1.0.1\"")
            }
        }
    }
}

class MagiskModulePlugin : Plugin<Project> {
    override fun apply(target: Project) {
        target.extensions.create<MagiskModuleExtension>("magiskModule")
    }
}
