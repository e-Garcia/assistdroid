plugins {
    alias(libs.plugins.android.application) apply false
    // kotlin-android removed: AGP 9.x integrates Kotlin support directly
    // alias(libs.plugins.kotlin.android) apply false
    alias(libs.plugins.kotlin.serialization) apply false
}

// Dependency locking (alice#222 step 5): a gradle.lockfile per module lists the resolved libraries, so the
// osv-scanner in Code checks can see them (it cannot read version catalogs or build scripts). Only the classpaths
// whose libraries ship in the app (compile/runtime classpaths, iOS klibs, common metadata) are locked: build tools
// (Android Lint, Swift export, compiler plugins) and tests resolve as before, so their advisories do not fail PRs.
// After changing a dependency: ./gradlew resolveAndLockAll --write-locks, then commit the changed gradle.lockfile(s);
// a build whose resolution no longer matches its lockfile fails and says which module to re-lock.
fun shipsInApp(configuration: String): Boolean {
    val shipped = listOf("CompileClasspath", "RuntimeClasspath", "CompileKlibraries")
    return !configuration.contains("test", ignoreCase = true) &&
        shipped.any { configuration.endsWith(it, ignoreCase = true) }
}

allprojects {
    dependencyLocking {
        // Kotlin 2.x relocates kotlin-stdlib-common into kotlin-stdlib: a build resolves it, then drops it, so a lock
        // entry for it fails the next build ("Did not resolve ... part of the dependency lock state"). No code in it.
        ignoredDependencies.add("org.jetbrains.kotlin:kotlin-stdlib-common")
    }
    configurations.configureEach {
        if (shipsInApp(name)) resolutionStrategy.activateDependencyLocking()
    }
    tasks.register("resolveAndLockAll") {
        notCompatibleWithConfigurationCache("resolves configurations at execution time")
        doFirst {
            require(gradle.startParameter.isWriteDependencyLocks) {
                "run as: ./gradlew resolveAndLockAll --write-locks"
            }
        }
        // The dependency graph only (not the files): that is what locking records, and resolving files would ask
        // AGP to pick artifact variants it cannot pick outside a real build (variant ambiguity).
        doLast {
            configurations
                .filter { it.isCanBeResolved && shipsInApp(it.name) }
                .forEach { it.incoming.resolutionResult.allComponents }
        }
    }
}
