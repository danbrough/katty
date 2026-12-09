plugins {
  id("io.github.danbrough.katty.kmp")
  id("io.github.danbrough.katty.dokka")
  id("io.github.danbrough.katty.publishing")
}


kotlin {


  sourceSets {
    commonMain {
      dependencies {
        implementation(libs.klog)
        api(projects.core)

        implementation(libs.kotlinx.io.core)
        implementation(libs.ktor.network)
        implementation(libs.ktor.io)
        implementation(libs.ktor.serialization.kotlinx.json)
        implementation(libs.ktor.serialization.kotlinx.cbor)
        implementation(libs.korlibs.compression)

        api(libs.ktor.client.websockets)
        implementation(libs.ktor.client.content.negotiation)
        implementation(libs.ktor.client.auth)
        api(libs.ktor.server.core)
        api(libs.ktor.server.websockets)
        implementation(libs.ktor.server.core)
        implementation(libs.ktor.server.cio)
        implementation(libs.ktor.server.content.negotiation)
        implementation(libs.ktor.server.forwarded.header)
        //implementation("io.ktor:ktor-server-forwarded-header:3.6.0")
        implementation(libs.ktor.server.auth)
        implementation(libs.ktor.server.cio)

        implementation(libs.ktor.http)
        //implementation(libs.kotlincrypto.md)
        implementation(libs.kotlincrypto.sha2)

      }
    }

    jvmMain {
      dependencies {
        implementation(libs.ktor.client.cio)
        implementation(libs.logback.classic)
      }
    }

    nativeMain {
      dependencies {
        implementation(libs.ktor.client.curl)
      }
    }

    webMain {
      dependencies {
        implementation(libs.ktor.client.cio)
      }
    }
  }
}







