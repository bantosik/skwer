// The Skwer server. No libraries besides the Kotlin standard library; the result is one jar.
plugins { kotlin("jvm") version "2.1.20" }

repositories { mavenCentral() }

kotlin { compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_21) } }
java { targetCompatibility = JavaVersion.VERSION_21 }

// The browser library, the documents and the examples are served from inside the jar.
tasks.processResources {
    from("../client/dist") { include("skwer.js", "skwer.d.ts"); into("static/client/dist") }
    from("../docs") { into("static/docs"); exclude(".*", "_*") }
    from("../examples") { into("static/examples"); exclude("**/.*", "**/_*") }
}

tasks.jar {
    archiveFileName.set("skwer.jar")
    manifest { attributes("Main-Class" to "skwer.MainKt") }
    duplicatesStrategy = DuplicatesStrategy.EXCLUDE
    from(configurations.runtimeClasspath.get().map { if (it.isDirectory) it else zipTree(it) }) { exclude("META-INF/*.kotlin_module", "META-INF/versions/**") }
}
