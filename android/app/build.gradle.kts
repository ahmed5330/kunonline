plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "com.kunonline.callerid"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.kunonline.callerid.stable"
        minSdk = 29
        targetSdk = 35
        // v2.9.31: customer-service board reads paged card rows (view=cards) so a big queue
        // opens on the first page instead of a ~700 KB response, plus live new-order prepend.
        // v2.9.30: the alert monitor runs as a specialUse foreground service (no dataSync 6h cap)
        // and stops cleanly in onTimeout, so Android 15 can never kill the app for it.
        // v2.9.29: instant new-order alerts (background monitor service), visible notification
        // permission state, and per-store alert settings.
        // v2.9.28: home reads /api/mobile/summary (6 metrics + recent orders), compact store
        // row, one-line call-card actions with a single header price, sectioned settings.
        // v2.9.27: compact call card with price, order ref and previous-order count.
        // v2.9.26: server-paged orders screen (/api/orders/page), lighter 10s page sync,
        // single-pass seven-day trend and no duplicate full-state downloads on the orders tab.
        // v2.9.36: Android security, stability & workflow hardening (reactive session StateFlow,
        // server-side logout & global 401 teardown, encrypted CallActivityStore, Android 14/15
        // FGS onTimeout/startForeground safety, private-storage off-UI-thread APK verification,
        // manual-jnt order creation, mandatory return reason + terminal locks, LazyColumn dedupe,
        // Accounting IO scope fix, Finance confirmed-only/collectedGross separation & Cairo dates).
        // v2.9.37: Parallel Finance & Inventory APIs (/api/catalog/products instead of full state),
        // native COD Reconciliation resolve UI, smooth qty/price decimal editing, synchronized
        // snapshot cache, zero composition-time I/O in V25Home, safe indexed LazyColumn keys,
        // scanner cancel/double-scan guards & deduped team chat bootstrap.
        versionCode = 168
        versionName = "2.9.37"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    buildTypes {
        release { isMinifyEnabled = false }
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
}

dependencies {
    implementation(platform("androidx.compose:compose-bom:2024.12.01"))
    implementation("androidx.activity:activity-compose:1.10.0")
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.7")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    implementation("com.google.android.gms:play-services-code-scanner:16.1.0")
    debugImplementation("androidx.compose.ui:ui-tooling")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
}
