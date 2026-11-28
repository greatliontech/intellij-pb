package com.greatliontech.pb.settings

import com.intellij.openapi.components.PersistentStateComponent
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.State
import com.intellij.openapi.components.Storage
import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project

@Service(Service.Level.PROJECT)
@State(name = "PbSettings", storages = [Storage("pb.xml")])
class PbSettings : PersistentStateComponent<PbSettings.State> {
    data class State(
        var pbPath: String = "pb",
        var includePaths: MutableList<String> = mutableListOf(),
        var configPath: String = "",
        var breakingBaseline: String = "",
    )

    private var myState = State()

    override fun getState(): State = myState

    override fun loadState(state: State) {
        myState = state
    }

    val effectivePbPath: String
        get() = myState.pbPath.trim().ifEmpty { "pb" }

    companion object {
        fun getInstance(project: Project): PbSettings = project.service()
    }
}
