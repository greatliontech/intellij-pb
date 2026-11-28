package com.greatliontech.pb.settings

import com.greatliontech.pb.lsp.PbLspLifecycle
import com.intellij.openapi.options.Configurable
import com.intellij.openapi.project.Project
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBTextArea
import com.intellij.ui.components.JBTextField
import com.intellij.util.ui.FormBuilder
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.JScrollPane

class PbConfigurable(private val project: Project) : Configurable {
    private var pbPathField: JBTextField? = null
    private var includePathsArea: JBTextArea? = null
    private var configPathField: JBTextField? = null
    private var breakingBaselineField: JBTextField? = null

    override fun getDisplayName(): String = "pb"

    override fun createComponent(): JComponent {
        val pbPath = JBTextField()
        val incArea = JBTextArea(4, 40)
        val cfgPath = JBTextField()
        val baseline = JBTextField()

        pbPathField = pbPath
        includePathsArea = incArea
        configPathField = cfgPath
        breakingBaselineField = baseline

        val panel = FormBuilder.createFormBuilder()
            .addLabeledComponent(JBLabel("pb executable path:"), pbPath, 1, false)
            .addLabeledComponent(JBLabel("Include directories (-I, one per line):"), JScrollPane(incArea), 1, true)
            .addLabeledComponent(JBLabel("Explicit pb.yaml path (--config):"), cfgPath, 1, false)
            .addLabeledComponent(JBLabel("Default breaking baseline (--against):"), baseline, 1, false)
            .addComponentFillVertically(JPanel(), 0)
            .panel

        reset()
        return panel
    }

    private fun effectiveUiPbPath(): String {
        return pbPathField?.text?.trim().orEmpty().ifEmpty { "pb" }
    }

    private fun parsedIncludePaths(): MutableList<String> {
        return (includePathsArea?.text ?: "")
            .lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .toMutableList()
    }

    override fun isModified(): Boolean {
        val st = PbSettings.getInstance(project).state
        return (effectiveUiPbPath() != st.pbPath) ||
            (parsedIncludePaths() != st.includePaths) ||
            (configPathField?.text?.trim().orEmpty() != st.configPath) ||
            (breakingBaselineField?.text?.trim().orEmpty() != st.breakingBaseline)
    }

    override fun apply() {
        val st = PbSettings.getInstance(project).state
        val prevPb = st.pbPath
        val prevIncs = st.includePaths.toList()
        val prevCfg = st.configPath

        st.pbPath = effectiveUiPbPath()
        st.includePaths = parsedIncludePaths()
        st.configPath = configPathField?.text?.trim().orEmpty()
        st.breakingBaseline = breakingBaselineField?.text?.trim().orEmpty()
        pbPathField?.text = st.pbPath

        if (st.pbPath != prevPb || st.includePaths != prevIncs || st.configPath != prevCfg) {
            PbLspLifecycle.restart(project)
        }
    }

    override fun reset() {
        val st = PbSettings.getInstance(project).state
        pbPathField?.text = st.pbPath
        includePathsArea?.text = st.includePaths.joinToString("\n")
        configPathField?.text = st.configPath
        breakingBaselineField?.text = st.breakingBaseline
    }

    override fun disposeUIResources() {
        pbPathField = null
        includePathsArea = null
        configPathField = null
        breakingBaselineField = null
    }
}
