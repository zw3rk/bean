// Root build. Cross-module coordinates live here; all real configuration is in
// the `cardano-bean.java-conventions` precompiled plugin (buildSrc/).

val committedSourceSha =
    providers.exec {
        commandLine("git", "rev-parse", "--verify", "HEAD^{commit}")
    }.standardOutput.asText.map(String::trim)
val requestedSourceSha = providers.gradleProperty("beanCutSha").orElse(committedSourceSha)
val sourceSha = requestedSourceSha.get()

require(sourceSha.matches(Regex("[0-9a-f]{40}"))) {
    "beanCutSha must be one exact lowercase 40-hex commit"
}
require(sourceSha == committedSourceSha.get()) {
    "beanCutSha must equal the checked-out commit ${committedSourceSha.get()}"
}
val cutVersion = "0.1.0-cut.${sourceSha.take(12)}"

allprojects {
    group = "com.zw3rk.bean"
    version = cutVersion
}

subprojects {
    tasks.withType<AbstractArchiveTask>().configureEach {
        isPreserveFileTimestamps = false
        isReproducibleFileOrder = true
    }
}
