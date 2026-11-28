package com.greatliontech.pb.vfs

import com.greatliontech.pb.core.PbCore
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.openapi.vfs.WritingAccessProvider

class PbReadOnlyWritingAccessProvider : WritingAccessProvider() {
    override fun requestWriting(files: Collection<VirtualFile>): Collection<VirtualFile> {
        return files.filter { PbCore.isCachedReadOnlyPath(it.path) }
    }

    override fun isPotentiallyWritable(file: VirtualFile): Boolean {
        return !PbCore.isCachedReadOnlyPath(file.path)
    }

    override fun getReadOnlyMessage(): String {
        return "Materialized external module and Well-Known Type files in the pb cache are read-only."
    }
}
