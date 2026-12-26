plugins { application }

group = "io.github.almeida96"
version = "0.1.0"

repositories { mavenCentral() }

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

application { mainClass = "io.github.almeida96.burnreplay.Main" }

dependencies {
    implementation("com.fasterxml.jackson.core:jackson-databind:2.22.4")
    testImplementation("org.junit.jupiter:junit-jupiter:6.1.3")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher:6.1.3")
}

dependencyLocking { lockAllConfigurations() }
tasks.test { useJUnitPlatform() }
tasks.withType<JavaCompile>().configureEach {
    options.encoding = "UTF-8"
    options.release = 17
}

tasks.jar {
    val libraries = configurations.runtimeClasspath
    inputs.files(libraries)
    doFirst {
        manifest.attributes(
            "Main-Class" to application.mainClass.get(),
            "Class-Path" to libraries.get().files.map { it.name }.sorted().joinToString(" ")
        )
    }
}

distributions {
    main {
        contents {
            from("README.md", "LICENSE")
            from("examples") { into("examples") }
            from("docs") { into("docs") }
        }
    }
}
