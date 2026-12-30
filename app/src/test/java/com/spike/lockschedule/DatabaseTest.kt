package com.spike.lockschedule

import com.spike.lockschedule.data.ScheduleDbHelper
import org.junit.After
import org.robolectric.util.ReflectionHelpers

// Each Robolectric application has its own SQLite directory and native handles.
abstract class DatabaseTest {
    @After fun resetDatabase() {
        val helper = ReflectionHelpers.getStaticField<ScheduleDbHelper?>(ScheduleDbHelper::class.java, "instance")
        helper?.close()
        ReflectionHelpers.setStaticField(ScheduleDbHelper::class.java, "instance", null)
    }
}
