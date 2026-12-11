package ar.edu.dai.robotmonitor.local

import android.content.Context
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Entity
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.Transaction
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import kotlinx.coroutines.flow.Flow

@Entity(tableName = "robots")
data class RobotEntity(
    @PrimaryKey val id: String,
    val name: String,
    val sector: String,
    val battery: Int,
    val status: String,
    val updatedAt: Long
)

// Tabla de una sola fila (id = 0) con la hora de la última consulta exitosa.
// La agregué porque con la tabla de robots vacía no se puede saber si la flota
// está confirmada vacía o si nunca se sincronizó (por ejemplo al reabrir la app).
@Entity(tableName = "sync_meta")
data class SyncMetaEntity(
    @PrimaryKey val id: Int = 0,
    val lastSuccessAt: Long
)

// Última solicitud de cada robot. No lo pedía la consigna, pero me pareció lógico
// que una solicitud en curso o con resultado desconocido no desaparezca si se cierra la app.
// state: EN_CURSO, ACEPTADA, RECHAZADA o DESCONOCIDA.
@Entity(tableName = "operations")
data class OperationEntity(
    @PrimaryKey val robotId: String,
    val state: String,
    val detail: String
)

@Dao
interface RobotDao {
    @Query("SELECT * FROM robots ORDER BY id")
    fun observarTodos(): Flow<List<RobotEntity>>

    @Query("SELECT lastSuccessAt FROM sync_meta WHERE id = 0")
    fun observarUltimaSync(): Flow<Long?>

    @Query("DELETE FROM robots")
    suspend fun eliminarTodos()

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertarTodos(robots: List<RobotEntity>)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun guardarSync(meta: SyncMetaEntity)

    @Query("SELECT * FROM operations")
    fun observarOperaciones(): Flow<List<OperationEntity>>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun guardarOperacion(op: OperationEntity)

    // Si la app se cerró con una solicitud EN_CURSO no sabemos cómo terminó: pasa a DESCONOCIDA.
    // No se reenvía nunca.
    @Query("UPDATE operations SET state = 'DESCONOCIDA', detail = 'Interrumpida por cierre de la app' WHERE state = 'EN_CURSO'")
    suspend fun marcarInterrumpidas()

    // Cada GET trae la flota completa, por eso borro e inserto todo junto.
    // Con @Transaction nadie ve la tabla a medio reemplazar y si algo falla hace rollback.
    @Transaction
    suspend fun reemplazarTodos(robots: List<RobotEntity>, syncAt: Long) {
        eliminarTodos()
        insertarTodos(robots)
        guardarSync(SyncMetaEntity(lastSuccessAt = syncAt))
    }
}

// Migración 1 a 2: solo crea sync_meta. No uso fallbackToDestructiveMigration
// para no perder los robots guardados.
val MIGRATION_1_2 = object : Migration(1, 2) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS `sync_meta` (" +
                "`id` INTEGER NOT NULL, `lastSuccessAt` INTEGER NOT NULL, PRIMARY KEY(`id`))"
        )
    }
}

// Migración 2 a 3: agrega la tabla de solicitudes.
val MIGRATION_2_3 = object : Migration(2, 3) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS `operations` (" +
                "`robotId` TEXT NOT NULL, `state` TEXT NOT NULL, `detail` TEXT NOT NULL, PRIMARY KEY(`robotId`))"
        )
    }
}

@Database(entities = [RobotEntity::class, SyncMetaEntity::class, OperationEntity::class], version = 3, exportSchema = false)
abstract class RobotDatabase : RoomDatabase() {
    abstract fun robotDao(): RobotDao

    companion object {
        @Volatile private var instance: RobotDatabase? = null
        fun get(context: Context): RobotDatabase = instance ?: synchronized(this) {
            instance ?: Room.databaseBuilder(context.applicationContext,
                RobotDatabase::class.java, "robots.db")
                .addMigrations(MIGRATION_1_2, MIGRATION_2_3)
                .build().also { instance = it }
        }
    }
}
