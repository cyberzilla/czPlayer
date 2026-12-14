package com.czplayer.di

import android.content.Context
import androidx.room.Room
import com.czplayer.core.autoskip.AutoSkipController
import com.czplayer.data.local.CzPlayerDao
import com.czplayer.data.local.CzPlayerDatabase
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
object AppModule {

    @Provides
    @Singleton
    fun provideDatabase(@ApplicationContext context: Context): CzPlayerDatabase =
        Room.databaseBuilder(
            context,
            CzPlayerDatabase::class.java,
            "czplayer.db"
        ).fallbackToDestructiveMigration(dropAllTables = true).build()

    @Provides
    fun provideDao(db: CzPlayerDatabase): CzPlayerDao = db.dao()

    @Provides
    @Singleton
    fun provideAutoSkipController(): AutoSkipController = AutoSkipController()
}
