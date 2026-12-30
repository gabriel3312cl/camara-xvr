plugins { id("org.jetbrains.kotlin.jvm") }
kotlin { compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) } }
java { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
dependencies {
    // Android ya trae org.json; en la JVM hace falta solo para compilar y probar.
    compileOnly("org.json:json:20240303")
    testImplementation("org.json:json:20240303")
    testImplementation(kotlin("test"))
}
tasks.test { useJUnitPlatform() }

// Herramientas de diagnóstico contra equipos reales. No forman parte de la app ni de las pruebas.
val tools: SourceSet by sourceSets.creating {
    compileClasspath += sourceSets.main.get().output
    runtimeClasspath += sourceSets.main.get().output
}
kotlin.target.compilations.run { getByName("tools").associateWith(getByName("main")) }
dependencies { "toolsImplementation"("org.json:json:20240303") }
listOf("XvrCli", "XvrRaw", "XvrSplit", "RtspProbe").forEach { name ->
    tasks.register<JavaExec>(name.replaceFirstChar(Char::lowercase)) {
        group = "diagnóstico"
        classpath = tools.runtimeClasspath
        mainClass.set("camaraxvr.tools.${name}Kt")
        workingDir = rootDir
    }
}
