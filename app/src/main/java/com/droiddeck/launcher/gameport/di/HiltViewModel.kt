package com.droiddeck.launcher.gameport.di

import androidx.compose.runtime.Composable
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewmodel.compose.viewModel

// Marks a ported GamePort view model; [GamePortViewModels] makes them.
@Retention(AnnotationRetention.RUNTIME)
@Target(AnnotationTarget.CLASS)
annotation class HiltViewModel

@Composable
inline fun <reified VM : ViewModel> hiltViewModel(): VM = viewModel(factory = GamePortViewModels)
