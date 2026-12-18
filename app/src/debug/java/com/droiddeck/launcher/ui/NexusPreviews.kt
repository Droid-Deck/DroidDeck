package com.droiddeck.launcher.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.droiddeck.launcher.nexus.NexusFomod
import com.droiddeck.launcher.nexus.NexusInstaller
import java.io.File

// A mod installer's first step: one required group and one free choice, as a Skyrim texture mod would ask.

private val previewConfig = """<config>
  <moduleName>Northern Skies</moduleName>
  <installSteps order="Explicit">
    <installStep name="Choose your skies">
      <optionalFileGroups order="Explicit">
        <group name="Texture size" type="SelectExactlyOne">
          <plugins order="Explicit">
            <plugin name="1K"><description>Lighter on memory. Best for handhelds with 8 GB or less.</description>
              <typeDescriptor><type name="Optional"/></typeDescriptor></plugin>
            <plugin name="2K"><description>Sharper clouds and auroras.</description>
              <typeDescriptor><type name="Recommended"/></typeDescriptor></plugin>
            <plugin name="4K"><description>Needs a large Data folder and plenty of video memory.</description>
              <typeDescriptor><type name="Optional"/></typeDescriptor></plugin>
          </plugins>
        </group>
        <group name="Extras" type="SelectAny">
          <plugins order="Explicit">
            <plugin name="Core files"><description>Meshes and the plugin.</description>
              <typeDescriptor><type name="Required"/></typeDescriptor></plugin>
            <plugin name="Darker nights"><description>Makes nights darker, outside and in interiors with windows.</description>
              <typeDescriptor><type name="Optional"/></typeDescriptor></plugin>
            <plugin name="Weather patch"><description>For a weather mod that is not installed.</description>
              <typeDescriptor><type name="NotUsable"/></typeDescriptor></plugin>
          </plugins>
        </group>
      </optionalFileGroups>
    </installStep>
    <installStep name="Patches"><optionalFileGroups><group name="Patches" type="SelectAny"><plugins/></group></optionalFileGroups></installStep>
  </installSteps>
</config>"""

@Composable
private fun FomodChoices() = PreviewHost {
    val context = LocalContext.current
    val choice = remember {
        val dir = File(context.cacheDir, "preview-fomod").apply { mkdirs() }
        val config = File(dir, "ModuleConfig.xml").apply { writeText(previewConfig) }
        val session = NexusFomod.Session(NexusFomod.parse(config)) { NexusFomod.FileState.MISSING }
        val target = NexusInstaller.Target(489830, "The Elder Scrolls V: Skyrim Special Edition", dir, null)
        val mod = NexusInstaller.Installed(489830, "skyrimspecialedition", 1704, 1, 1, "Northern Skies", "Main", "1.0", emptyList(), 0, 0)
        NexusInstaller.Choice(target, mod, dir, "", session)
    }
    FrontEndScreen(sampleState(pageKey = NEXUS_TAB), sampleActions) {
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 28.dp, vertical = 20.dp)) { NexusFomodChoices(choice) }
    }
}

@DroidDeckPreviews @Composable private fun NexusFomodPreview() = FomodChoices()

internal val nexusPreviewCases = listOf(PreviewCase("nexus-fomod") { FomodChoices() })
