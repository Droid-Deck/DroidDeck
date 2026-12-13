package com.droiddeck.launcher.gameport.di

import javax.inject.Qualifier

// Marks the application Context a ported GamePort class asks for; GamePortGraph passes it by hand.
@Qualifier
@Retention(AnnotationRetention.RUNTIME)
annotation class ApplicationContext
