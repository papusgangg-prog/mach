package com.example.mach_ui_1.data

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import com.example.mach_ui_1.data.dao.MessageDao
import com.example.mach_ui_1.data.dao.PeerDao
import com.example.mach_ui_1.data.entity.MessageEntity
import com.example.mach_ui_1.data.entity.PeerEntity

/**
 * Room database for the MACH mesh network.
 * Persists messages, peers, and groups across app restarts.
 */
@Database(
    entities = [MessageEntity::class, PeerEntity::class],
    version = 1,
    exportSchema = false
)
abstract class MachDatabase : RoomDatabase() {

    abstract fun messageDao(): MessageDao
    abstract fun peerDao(): PeerDao

    companion object {
        @Volatile
        private var INSTANCE: MachDatabase? = null

        fun getInstance(context: Context): MachDatabase {
            return INSTANCE ?: synchronized(this) {
                val instance = Room.databaseBuilder(
                    context.applicationContext,
                    MachDatabase::class.java,
                    "mach_mesh.db"
                )
                    .fallbackToDestructiveMigration()
                    .build()
                INSTANCE = instance
                instance
            }
        }
    }
}
