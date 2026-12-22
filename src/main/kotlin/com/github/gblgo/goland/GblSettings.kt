package com.github.gblgo.goland

import com.intellij.openapi.components.PersistentStateComponent
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.State
import com.intellij.openapi.components.Storage
import com.intellij.openapi.options.Configurable
import com.intellij.openapi.project.Project
import com.intellij.ui.components.JBTextField
import java.awt.GridLayout
import javax.swing.JComponent
import javax.swing.JLabel
import javax.swing.JPanel

@Service(Service.Level.PROJECT)
@State(name = "GblSettings", storages = [Storage("gbl.xml")])
internal class GblSettings : PersistentStateComponent<GblSettings.Options> {
    data class Options(var applicationDirectory: String = "", var buildTags: String = "", var goExecutable: String = "",
                       var cliExecutable: String = "")
    private var options = Options()
    override fun getState() = options
    override fun loadState(state: Options) { options = state }
    fun flags() = options.buildTags.split(',', ' ', '\n').filter { it.isNotBlank() }.let {
        if (it.isEmpty()) emptyList() else listOf("-tags=${it.joinToString(",")}")
    }
}

internal class GblConfigurable(private val project: Project) : Configurable {
    private val application = JBTextField()
    private val tags = JBTextField()
    private val go = JBTextField()
    private val cli = JBTextField()
    override fun getDisplayName() = "GBL"
    override fun createComponent(): JComponent = JPanel(GridLayout(0, 1, 0, 8)).apply {
        add(JLabel("Application directory (relative to project; empty discovers main packages)")); add(application)
        add(JLabel("Build tags (comma separated)")); add(tags)
        add(JLabel("Go executable (empty uses the project Go SDK)")); add(go)
        add(JLabel("GBL executable (optional absolute path to the standalone CLI)")); add(cli)
        reset()
    }
    override fun reset() {
        val state = project.getService(GblSettings::class.java).state
        application.text = state.applicationDirectory; tags.text = state.buildTags; go.text = state.goExecutable
        cli.text = state.cliExecutable
    }
    override fun isModified(): Boolean {
        val state = project.getService(GblSettings::class.java).state
        return application.text != state.applicationDirectory || tags.text != state.buildTags || go.text != state.goExecutable ||
            cli.text != state.cliExecutable
    }
    override fun apply() {
        project.getService(GblSettings::class.java).loadState(GblSettings.Options(application.text.trim(), tags.text.trim(), go.text.trim(), cli.text.trim()))
        project.getService(GblProjectService::class.java).schedule()
    }
}
