package com.samourai.sentinel.ui

/**
 * The lock / no-PIN entry as started from the Tasks title gesture. It
 * runs [EntryActivity] unchanged; the manifest gives it a neutral theme
 * (plain window background, generic splash icon on API 31+), the label
 * Tasks and the generic icon, so nothing shows Sentinel before the PIN
 * pad. Normal launches never use it.
 */
class TasksEntryActivity : EntryActivity()
