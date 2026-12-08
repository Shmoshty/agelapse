package com.agelapse.app

import android.app.Application
import com.agelapse.app.data.AgelapseRepository
import com.agelapse.app.reminders.ReminderScheduler

class AgelapseApp : Application() {
    val repository: AgelapseRepository by lazy {
        AgelapseRepository(this)
    }

    override fun onCreate() {
        super.onCreate()
        ReminderScheduler.ensureChannel(this)
    }
}
