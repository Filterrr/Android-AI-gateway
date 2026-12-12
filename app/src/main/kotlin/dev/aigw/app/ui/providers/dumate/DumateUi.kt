package dev.aigw.app.ui.providers.dumate

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import dev.aigw.app.ui.SectionCard
import dev.aigw.app.ui.SectionLabel
import dev.aigw.app.ui.providers.ProviderUi
import dev.aigw.app.ui.providers.ProviderUiActions
import dev.aigw.core.pool.AccountStatus

/**
 * 百度搭子（DuMate）界面组件。
 *
 * 个人版没有 API Key、也没有 OAuth，唯一可用的凭证是**网页 Cookie**
 * （关键的是 httpOnly 的 `BDUSS`，所以只能从开发者工具复制，`document.cookie` 拿不到）。
 * 因此这里只提供一条路：粘贴 Cookie。
 *
 * 登录页推荐 `https://www.dumate.cn/app`（会自动跳百度云 SSO）。
 */
object DumateUi : ProviderUi {

    override val id: String = "dumate"

    override fun description(): String = "百度搭子网页 Cookie，用网页端积分对话"

    @Composable
    override fun Icon(modifier: Modifier) {
        Icon(
            Icons.Filled.AutoAwesome,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.primary,
            modifier = modifier,
        )
    }

    @Composable
    override fun LoginEntry(accounts: List<AccountStatus>, actions: ProviderUiActions) {
        var raw by remember { mutableStateOf("") }

        SectionCard {
            SectionLabel("添加账号")
            Text(
                text = "在浏览器登录 https://www.dumate.cn/app，打开开发者工具 → " +
                    "Application → Cookies，复制整串 Cookie 粘贴到下面。\n" +
                    "关键是 httpOnly 的 BDUSS，document.cookie 取不到，必须这样复制。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            OutlinedTextField(
                value = raw,
                onValueChange = { raw = it },
                label = { Text("Cookie（BDUSS=…; bce-user-info=…）") },
                minLines = 3,
                modifier = Modifier.fillMaxWidth(),
            )
            Button(
                onClick = { actions.onImport(id, raw.trim()) },
                enabled = raw.isNotBlank(),
                modifier = Modifier.fillMaxWidth(),
            ) { Text("导入账号") }
        }
    }
}
