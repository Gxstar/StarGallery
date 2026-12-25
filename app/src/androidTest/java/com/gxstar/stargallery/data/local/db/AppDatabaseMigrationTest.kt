package com.gxstar.stargallery.data.local.db

import androidx.room.testing.MigrationTestHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Room 迁移回归测试：
 * 从 schema v2（最早的已提交 schema，v1 无 schema JSON）一路迁移到当前版本 v12，
 * 验证 schema 校验通过且已有照片数据完整保留。
 */
@RunWith(AndroidJUnit4::class)
class AppDatabaseMigrationTest {

    @get:Rule
    val helper = MigrationTestHelper(
        InstrumentationRegistry.getInstrumentation(),
        AppDatabase::class.java,
        emptyList(),
        FrameworkSQLiteOpenHelperFactory()
    )

    private val migrations = arrayOf(
        AppDatabase.MIGRATION_2_3,
        AppDatabase.MIGRATION_3_4,
        AppDatabase.MIGRATION_4_5,
        AppDatabase.MIGRATION_5_6,
        AppDatabase.MIGRATION_6_7,
        AppDatabase.MIGRATION_7_8,
        AppDatabase.MIGRATION_8_9,
        AppDatabase.MIGRATION_9_10,
        AppDatabase.MIGRATION_10_11,
        AppDatabase.MIGRATION_11_12
    )

    @Test
    fun migrate2To12_preservesExistingPhotoAndDefaultsNewColumns() {
        val dbName = "migration-2-12-test.db"
        helper.createDatabase(dbName, 2).apply {
            execSQL(
                """
                INSERT INTO photos
                (id, uri, dateTaken, dateModified, dateAdded, mimeType, width, height, size,
                 bucketId, bucketName, orientation, isFavorite, isHidden,
                 cameraMake, cameraModel, lensModel)
                VALUES (1, 'content://media/external/images/media/1',
                        1700000000000, 1700000000, 1700000000,
                        'image/jpeg', 4000, 3000, 2048,
                        100, 'Camera', 0, 1, 0,
                        'Xiaomi', 'Xiaomi 17', '23mm f/1.67')
                """.trimIndent()
            )
            close()
        }

        val db = helper.runMigrationsAndValidate(dbName, 12, true, *migrations)
        db.query(
            """
            SELECT id, bucketName, isFavorite, cameraMake, displayName,
                   isHdr, isTrashed, thumbnailPath
            FROM photos WHERE id = 1
            """.trimIndent()
        ).use { cursor ->
            assertTrue("迁移后原数据应保留", cursor.moveToFirst())
            assertEquals(1L, cursor.getLong(0))
            assertEquals("Camera", cursor.getString(1))
            assertEquals(1, cursor.getInt(2))
            assertEquals("Xiaomi", cursor.getString(3))
            assertTrue("v3 新增的 displayName 应为 NULL", cursor.isNull(4))
            assertEquals("v11 新增 isHdr 默认 0", 0, cursor.getInt(5))
            assertEquals("v12 新增 isTrashed 默认 0", 0, cursor.getInt(6))
            assertTrue("v8 新增 thumbnailPath 应为 NULL", cursor.isNull(7))
        }
        db.close()
    }
}
