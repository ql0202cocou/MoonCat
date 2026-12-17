/*******************************************************************************
 *                                                                             *
 *  Copyright (C) 2017 by Max Lv <max.c.lv@gmail.com>                          *
 *  Copyright (C) 2017 by Mygod Studio <contact-shadowsocks-android@mygod.be>  *
 *                                                                             *
 *  This program is free software: you can redistribute it and/or modify       *
 *  it under the terms of the GNU General Public License as published by       *
 *  the Free Software Foundation, either version 3 of the License, or          *
 *  (at your option) any later version.                                        *
 *                                                                             *
 *  This program is distributed in the hope that it will be useful,            *
 *  but WITHOUT ANY WARRANTY; without even the implied warranty of             *
 *  MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the              *
 *  GNU General Public License for more details.                               *
 *                                                                             *
 *  You should have received a copy of the GNU General Public License          *
 *  along with this program. If not, see <http://www.gnu.org/licenses/>.       *
 *                                                                             *
 *******************************************************************************/

package io.nekohasekai.sagernet

import android.content.Intent
import android.os.Bundle
import android.widget.Toast
import androidx.core.content.pm.ShortcutInfoCompat
import androidx.core.content.pm.ShortcutManagerCompat
import androidx.core.graphics.drawable.IconCompat
import io.nekohasekai.sagernet.aidl.ISagerNetService
import io.nekohasekai.sagernet.bg.BaseService
import io.nekohasekai.sagernet.bg.stateOrStopped
import io.nekohasekai.sagernet.database.DataStore
import io.nekohasekai.sagernet.database.ProfileRepository
import io.nekohasekai.sagernet.ktx.onMainDispatcher
import io.nekohasekai.sagernet.ktx.runOnDefaultDispatcher
import io.nekohasekai.sagernet.ui.ServiceShortcutActivity

@Suppress("DEPRECATION")
class QuickToggleShortcut : ServiceShortcutActivity() {
    private var profileId = -1L

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (intent.action == Intent.ACTION_CREATE_SHORTCUT) {
            setResult(RESULT_OK, ShortcutManagerCompat.createShortcutResultIntent(this,
                ShortcutInfoCompat.Builder(this, "toggle")
                    .setIntent(Intent(this,
                        QuickToggleShortcut::class.java).setAction(Intent.ACTION_MAIN))
                    .setIcon(IconCompat.createWithResource(this,
                        R.drawable.ic_qu_shadowsocks_launcher))
                    .setShortLabel(getString(R.string.quick_toggle))
                    .build()))
            finish()
        } else {
            // The exported creator alias only handles ACTION_CREATE_SHORTCUT.
            // Actual toggle intents target this non-exported activity.
            if (intent.component?.className != QuickToggleShortcut::class.java.name) {
                finish()
                return
            }
            profileId = intent.getLongExtra(EXTRA_PROFILE, -1L)
            if (profileId < 0) {
                if (connectOrFinish()) reportShortcutUsed("toggle")
                return
            }
            val generation = if (intent.hasExtra(EXTRA_GENERATION)) intent.getLongExtra(EXTRA_GENERATION, 0L) else null
            // 节点的快捷方式先在后台核对目标：节点已删除或数据已从备份恢复（同一 id 可能换成了别的节点）时
            // 只提示，不改选择、不动当前连接
            runOnDefaultDispatcher {
                val valid = targetValid(profileId, generation)
                onMainDispatcher {
                    if (isFinishing || isDestroyed) return@onMainDispatcher
                    if (!valid) {
                        Toast.makeText(this@QuickToggleShortcut, R.string.shortcut_profile_unavailable, Toast.LENGTH_LONG)
                            .show()
                        finish()
                        return@onMainDispatcher
                    }
                    if (!connectOrFinish()) return@onMainDispatcher
                    if (profileId != DataStore.selectedProxy &&
                        ShortcutManagerCompat.getShortcuts(this@QuickToggleShortcut, ShortcutManagerCompat.FLAG_MATCH_PINNED)
                            .none { it.id == "shortcut-profile-$profileId" }
                    ) {
                        profileId = -1L
                    }
                    reportShortcutUsed(if (profileId >= 0) "shortcut-profile-$profileId" else "toggle")
                }
            }
        }
    }

    companion object {
        const val EXTRA_PROFILE = "profile"
        // 创建快捷方式时的数据世代（SagerDatabase.dataGeneration），只有从备份恢复节点与分组时才变
        const val EXTRA_GENERATION = "generation"

        // 节点还在，且快捷方式记下的世代与当前一致。修复前创建的快捷方式没有世代，只核对节点是否存在
        internal fun targetValid(profileId: Long, generation: Long?): Boolean {
            val (_, current) = ProfileRepository.getProfileWithGeneration(profileId) ?: return false
            return generation == null || generation == current
        }
    }

    override fun onServiceConnected(service: ISagerNetService) {
        val state = service.stateOrStopped
        when {
            state.canStop -> {
                if (profileId == DataStore.selectedProxy || profileId == -1L) {
                    SagerNet.stopService()
                } else {
                    DataStore.selectedProxy = profileId
                    SagerNet.reloadService()
                }
            }
            state == BaseService.State.Stopped -> {
                if (profileId >= 0L) DataStore.selectedProxy = profileId
                SagerNet.startService()
            }
        }
        finish()
    }
}
