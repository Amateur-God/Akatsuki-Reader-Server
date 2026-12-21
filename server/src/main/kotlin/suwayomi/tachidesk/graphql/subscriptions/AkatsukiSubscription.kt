package suwayomi.tachidesk.graphql.subscriptions

/*
 * Akatsuki fork addition: live updates for the Akatsuki Reader app.
 */

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import suwayomi.tachidesk.akatsuki.MigrationLog
import suwayomi.tachidesk.graphql.akatsuki.AkatsukiMigration
import suwayomi.tachidesk.graphql.directives.RequireAuth

class AkatsukiSubscription {
    /** Each library migration as it is recorded (web UI or app), so other clients move their entry at once. */
    @RequireAuth
    fun akatsukiMigrationRecorded(): Flow<AkatsukiMigration> = MigrationLog.recorded.map(::AkatsukiMigration)
}
