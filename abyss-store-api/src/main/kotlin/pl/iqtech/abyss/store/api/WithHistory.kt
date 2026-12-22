package pl.iqtech.abyss.store.api

// Keeps every committed state of this node type in node_history. Persistent store only.
// Adding it to an existing type, or back to one that had it, can leave rows that block re-created ids: run the
// node_history cleanup in ysql-schema.sql.
@Target(AnnotationTarget.CLASS)
@Retention(AnnotationRetention.RUNTIME)
annotation class WithHistory
