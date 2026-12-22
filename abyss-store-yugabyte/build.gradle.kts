tasks.test {
    if (project.hasProperty("perf")) systemProperty("perf", "true")
}

dependencies {
    implementation(project(":abyss-store-api"))
    implementation(libs.hikari)
    implementation(libs.yugabyte.jdbc)
    implementation(libs.datastax.driver)
    implementation(libs.slf4j.api)
    testImplementation(kotlin("test"))
    // Test-only: ModifyEdgeSameKeyStoreTest drives the graph API down to the real store's SQL.
    testImplementation(project(":abyss-graph"))
    testImplementation(libs.hazelcast)
    // Stock pgjdbc for tests that open raw jdbc:postgresql:// connections (ConnectionTest,
    // LoadTest raw datasources, YsqlPartitionScanFeasibilityTest). The smart driver above is
    // fully relocated to com.yugabyte.* / jdbc:yugabytedb:, so the two never collide.
    testImplementation(libs.postgresql)
}
