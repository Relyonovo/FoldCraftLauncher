package com.tungsten.fcl.ui.account

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import com.tungsten.fcl.databinding.DialogNeteaseBinding
import com.tungsten.fcl.setting.Accounts
import com.tungsten.fcl.ui.UIManager
import com.tungsten.fclcore.auth.netease.NetEaseAccount
import com.tungsten.fclcore.auth.netease.NetEaseClient
import com.tungsten.fcllibrary.component.dialog.FCLDialog
import com.tungsten.fcllibrary.util.ConvertUtils
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * NetEase SMS/password/Sauth login, plus server and character picking for the
 * Java 1.8.9 loopback proxy flow. The picked server and role are stored on the
 * resulting [NetEaseAccount].
 */
class NetEaseAccountDialog(context: Context) : FCLDialog(context) {

    private val binding: DialogNeteaseBinding = DialogNeteaseBinding.inflate(layoutInflater)
    private val main = Handler(Looper.getMainLooper())
    private val executor: ExecutorService = Executors.newSingleThreadExecutor()

    private var mode = Mode.SMS
    private var authMode = Mode.SMS
    private var session: NetEaseClient.Session? = null
    private var servers: List<NetEaseClient.Server> = emptyList()
    private var roles: List<String> = emptyList()
    private var selectedServer: NetEaseClient.Server? = null
    private var selectedInfo: NetEaseClient.ServerInfo? = null
    private var selectedEndpoint: NetEaseClient.Endpoint? = null
    private var busy = false
    private var smsUpPhone: String? = null
    private var smsUpContent: String? = null
    private var selectedVersion: String = "1.8.9"

    private enum class Mode { SMS, PASSWORD, SAUTH, SEARCH, ROLES, CREATE_ROLE }

    private data class ServerSelection(
        val info: NetEaseClient.ServerInfo,
        val roles: List<String>,
        val endpoint: NetEaseClient.Endpoint,
        val version: String
    )

    init {
        window?.setLayout(ConvertUtils.dip2px(context, 400f), ViewGroup.LayoutParams.WRAP_CONTENT)
        setContentView(binding.root)
        setCancelable(true)
        binding.action.setOnClickListener { onAction() }
        binding.sendCode.setOnClickListener { onSendCode() }
        binding.back.setOnClickListener { onBack() }
        binding.methodSwitch.setOnClickListener { onMethodSwitch() }
        binding.cancel.setOnClickListener { dismiss() }
        binding.list.setOnItemClickListener { _, _, position, _ -> onServerOrRole(position) }
        showMode(Mode.SMS)
    }

    override fun dismiss() {
        super.dismiss()
        executor.shutdownNow()
    }

    private fun showMode(next: Mode) {
        mode = next
        smsUpPhone = null
        smsUpContent = null
        binding.input.isEnabled = true
        binding.password.isEnabled = true
        binding.sendCode.isEnabled = true
        binding.methodSwitch.isEnabled = true
        binding.action.isEnabled = true
        binding.action.visibility = View.VISIBLE
        binding.list.visibility = View.GONE
        binding.input.visibility = View.VISIBLE
        binding.back.visibility = View.GONE
        binding.password.visibility = View.GONE
        binding.sendCode.visibility = View.GONE
        binding.methodSwitch.visibility = View.GONE
        binding.list.adapter = null
        when (next) {
            Mode.SMS -> {
                binding.title.text = "网易账号（脱盒）"
                binding.status.text = "用手机号和短信验证码登录"
                binding.input.hint = "手机号"
                binding.input.inputType = InputType.TYPE_CLASS_TEXT
                binding.input.minLines = 1
                binding.input.maxLines = 1
                binding.input.gravity = android.view.Gravity.CENTER_VERTICAL
                binding.input.setText("")
                binding.password.hint = "短信验证码"
                binding.password.inputType = InputType.TYPE_CLASS_NUMBER
                binding.password.setText("")
                binding.password.visibility = View.VISIBLE
                binding.sendCode.visibility = View.VISIBLE
                binding.sendCode.text = "获取验证码"
                binding.action.text = "登录"
                binding.methodSwitch.visibility = View.VISIBLE
                binding.methodSwitch.text = "改用账号密码"
            }
            Mode.PASSWORD -> {
                binding.title.text = "网易账号（脱盒）"
                binding.status.text = "用网易手机号或邮箱密码登录"
                binding.input.hint = "网易手机号 / 邮箱"
                binding.input.inputType = InputType.TYPE_CLASS_TEXT
                binding.input.minLines = 1
                binding.input.maxLines = 1
                binding.input.gravity = android.view.Gravity.CENTER_VERTICAL
                binding.input.setText("")
                binding.password.hint = "密码"
                binding.password.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
                binding.password.setText("")
                binding.password.visibility = View.VISIBLE
                binding.action.text = "登录"
                binding.methodSwitch.visibility = View.VISIBLE
                binding.methodSwitch.text = "改用 Sauth/Cookie"
            }
            Mode.SAUTH -> {
                binding.title.text = "网易账号（脱盒）"
                binding.status.text = "粘贴 Sauth/Cookie 登录"
                binding.input.hint = "粘贴 Sauth / Cookie（整段 JSON 也可以）"
                binding.input.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
                binding.input.minLines = 3
                binding.input.maxLines = 8
                binding.input.gravity = android.view.Gravity.TOP or android.view.Gravity.START
                binding.input.setText("")
                binding.action.text = "登录"
                binding.methodSwitch.visibility = View.VISIBLE
                binding.methodSwitch.text = "改用短信验证码"
            }
            Mode.SEARCH -> {
                binding.title.text = if (session == null) "网易账号" else "网易服务器"
                binding.status.text = "搜索要进入的服务器（1.21.11 / 1.8.9）"
                binding.input.hint = "输入服务器名称"
                binding.input.inputType = InputType.TYPE_CLASS_TEXT
                binding.input.minLines = 1
                binding.input.maxLines = 1
                binding.input.gravity = android.view.Gravity.CENTER_VERTICAL
                binding.input.setText("")
                binding.action.text = "搜索"
                binding.back.visibility = View.VISIBLE
                binding.list.visibility = View.VISIBLE
                setList(servers.map { it.toString() })
            }
            Mode.ROLES -> {
                binding.title.text = selectedInfo?.name ?: selectedServer?.name ?: "选择角色"
                binding.status.text = "选择要进入服务器的角色，或新建角色"
                binding.input.visibility = View.GONE
                binding.action.visibility = View.GONE
                binding.back.visibility = View.VISIBLE
                binding.list.visibility = View.VISIBLE
                setList(listOf("＋ 新建角色") + roles)
            }
            Mode.CREATE_ROLE -> {
                binding.title.text = selectedInfo?.name ?: selectedServer?.name ?: "创建角色"
                binding.status.text = "输入角色名（1-16 个字符）"
                binding.input.hint = "角色名"
                binding.input.inputType = InputType.TYPE_CLASS_TEXT
                binding.input.minLines = 1
                binding.input.maxLines = 1
                binding.input.gravity = android.view.Gravity.CENTER_VERTICAL
                binding.input.setText("")
                binding.action.text = "创建"
                binding.back.visibility = View.VISIBLE
            }
        }
    }

    private fun setList(items: List<String>) {
        binding.list.adapter = ArrayAdapter(context, android.R.layout.simple_list_item_1, items)
    }

    private fun onMethodSwitch() {
        if (busy) return
        when (mode) {
            Mode.SMS -> showMode(Mode.PASSWORD)
            Mode.PASSWORD -> showMode(Mode.SAUTH)
            Mode.SAUTH -> showMode(Mode.SMS)
            else -> Unit
        }
    }

    private fun onBack() {
        if (busy) return
        when (mode) {
            Mode.CREATE_ROLE -> showMode(Mode.ROLES)
            Mode.ROLES -> showMode(Mode.SEARCH)
            Mode.SEARCH -> {
                session = null
                showMode(authMode)
            }
            else -> Unit
        }
    }

    private fun onAction() {
        if (busy) return
        when (mode) {
            Mode.SMS -> if (smsUpContent != null) confirmSmsUp() else smsLogin()
            Mode.PASSWORD -> passwordLogin()
            Mode.SAUTH -> sauthLogin()
            Mode.SEARCH -> search()
            Mode.CREATE_ROLE -> createRole()
            else -> Unit
        }
    }

    private fun onSendCode() {
        if (busy) return
        val phone = binding.input.text?.toString().orEmpty().trim()
        if (phone.isEmpty()) {
            binding.status.text = "请输入手机号"
            return
        }
        setBusy(true, "正在获取短信验证…")
        submit({ NetEaseClient.requestLoginSms(phone) }) { request, error ->
            setBusy(false)
            if (error != null || request == null) {
                binding.status.text = "获取短信验证失败：" + errorText(error)
                return@submit
            }
            when {
                request.ticket.isNotEmpty() -> {
                    setBusy(true, "短信验证已通过，正在完成登录…")
                    submit({ NetEaseClient.loginWithLoginSmsTicket(phone, request.ticket) }) { result, loginError ->
                        handleAuthResult(result, loginError, Mode.SMS)
                    }
                }
                request.needsUpSms() -> {
                    smsUpPhone = phone
                    smsUpContent = request.smsContent
                    binding.password.visibility = View.GONE
                    binding.password.setText("")
                    binding.action.text = "我已发送"
                    binding.sendCode.text = "重新获取"
                    val instruction = "请用本机编辑短信「" + request.smsContent + "」发送到 " +
                            request.smsNumber + "，发送后点「我已发送」"
                    binding.status.text = request.tips.ifEmpty { instruction }
                }
                else -> {
                    smsUpPhone = null
                    smsUpContent = null
                    binding.password.visibility = View.VISIBLE
                    binding.password.hint = "短信验证码"
                    binding.password.setText("")
                    binding.action.text = "登录"
                    binding.sendCode.text = "获取验证码"
                    binding.status.text = "验证码已发送，请查收短信并填写"
                }
            }
        }
    }

    private fun confirmSmsUp() {
        val phone = smsUpPhone ?: binding.input.text?.toString().orEmpty().trim()
        val content = smsUpContent
        if (phone.isEmpty()) {
            binding.status.text = "请输入手机号"
            return
        }
        if (content.isNullOrEmpty()) {
            binding.status.text = "没有待确认的短信验证"
            return
        }
        setBusy(true, "正在确认短信验证…")
        submit({ NetEaseClient.confirmLoginSmsUp(phone, content) }) { result, error ->
            if (error != null || result == null) {
                setBusy(false)
                binding.status.text = "短信验证未通过：" + errorText(error)
            } else {
                handleAuthResult(result, null, Mode.SMS)
            }
        }
    }

    private fun smsLogin() {
        val phone = binding.input.text?.toString().orEmpty().trim()
        val code = binding.password.text?.toString().orEmpty().trim()
        if (phone.isEmpty()) {
            binding.status.text = "请输入手机号"
            return
        }
        if (code.isEmpty()) {
            binding.status.text = "请输入短信验证码"
            return
        }
        setBusy(true, "正在登录网易账号…")
        submit({ NetEaseClient.loginWithPhoneSms(phone, code) }) { result, error ->
            handleAuthResult(result, error, Mode.SMS)
        }
    }

    private fun createRole() {
        val current = session ?: return
        val server = selectedServer ?: return
        val name = binding.input.text?.toString().orEmpty().trim()
        if (name.isEmpty()) {
            binding.status.text = "请输入角色名"
            return
        }
        if (name.length > 16) {
            binding.status.text = "角色名不能超过 16 个字符"
            return
        }
        setBusy(true, "正在创建角色…")
        submit({ NetEaseClient.createRole(current, server.id, name) }) { _, error ->
            setBusy(false)
            if (error != null) {
                binding.status.text = "创建角色失败：" + errorText(error)
            } else {
                if (!roles.contains(name)) {
                    roles = roles + name
                }
                showMode(Mode.ROLES)
                binding.status.text = "角色已创建，请选择该角色"
            }
        }
    }

    private fun passwordLogin() {
        val account = binding.input.text?.toString().orEmpty().trim()
        val password = binding.password.text?.toString().orEmpty()
        if (account.isEmpty()) {
            binding.status.text = "请输入网易手机号或邮箱"
            return
        }
        if (password.isEmpty()) {
            binding.status.text = "请输入密码"
            return
        }
        setBusy(true, "正在登录网易账号…")
        submit({ NetEaseClient.loginWithCredentials(account, password) }) { result, error ->
            if (error != null && NetEaseClient.isPhoneLogin(account) &&
                error.message?.contains("短信验证码") == true) {
                // NetEase requires SMS verification on a new/untrusted device. Keep this
                // device identity, let the user verify once, then password login can reuse it.
                setBusy(false)
                showMode(Mode.SMS)
                binding.input.setText(account)
                binding.status.text = "该设备需要短信验证：已切到短信登录，点“获取验证码”"
            } else {
                handleAuthResult(result, error, Mode.PASSWORD)
            }
        }
    }

    private fun sauthLogin() {
        val raw = binding.input.text?.toString().orEmpty().trim()
        if (raw.isEmpty()) {
            binding.status.text = "请先粘贴 Sauth/Cookie"
            return
        }
        setBusy(true, "正在登录网易账号…")
        submit({ NetEaseClient.loginWithSauth(raw) }) { result, error ->
            handleAuthResult(result, error, Mode.SAUTH)
        }
    }

    private fun handleAuthResult(result: NetEaseClient.Session?, error: Throwable?, usedMode: Mode) {
        setBusy(false)
        if (error != null || result == null) {
            binding.status.text = "登录失败：" + errorText(error)
        } else {
            session = result
            authMode = usedMode
            binding.status.text = "登录成功（账号 ${result.userId}），搜索要进入的服务器"
            showMode(Mode.SEARCH)
        }
    }

    private fun search() {
        val current = session ?: return
        val keyword = binding.input.text?.toString().orEmpty().trim()
        if (keyword.isEmpty()) {
            binding.status.text = "请输入服务器名称"
            return
        }
        setBusy(true, "正在搜索服务器…")
        submit({ NetEaseClient.searchServers(current, keyword) }) { result, error ->
            setBusy(false)
            if (error != null || result == null) {
                binding.status.text = "搜索失败：" + errorText(error)
            } else {
                servers = result
                if (result.isEmpty()) {
                    binding.status.text = "没有找到服务器"
                } else {
                    binding.status.text = "找到 ${result.size} 个服务器，点击选择"
                }
                setList(result.map { it.toString() })
            }
        }
    }

    private fun onServerOrRole(position: Int) {
        if (busy) return
        when (mode) {
            Mode.SEARCH -> {
                val server = servers.getOrNull(position) ?: return
                val current = session ?: return
                selectedServer = server
                if (server.id.isEmpty()) {
                    binding.status.text = "服务器缺少 ID"
                    return
                }
                setBusy(true, "正在检查服务器版本和角色…")
                submit({
                    val info = NetEaseClient.fetchServerInfo(current, server.id)
                    val versions = info.versions.map { it.trim() }
                    val version = when {
                        versions.contains("1.21.11") -> "1.21.11"
                        versions.contains("1.8.9") -> "1.8.9"
                        else -> throw IllegalStateException("该服务器不支持 Java 1.21.11 / 1.8.9（支持：" + versions.joinToString(", ") + "）")
                    }
                    val roleList = NetEaseClient.fetchRoles(current, server.id)
                    val endpoint = try {
                        NetEaseClient.fetchServerAddress(current, server.id)
                    } catch (e: Exception) {
                        if (info.fallbackHost.isNotEmpty() && info.fallbackPort > 0) {
                            NetEaseClient.Endpoint(info.fallbackHost, info.fallbackPort)
                        } else {
                            throw e
                        }
                    }
                    ServerSelection(info, roleList, endpoint, version)
                }) { result2, error2 ->
                    setBusy(false)
                    if (error2 != null || result2 == null) {
                        binding.status.text = "无法进入：" + errorText(error2)
                    } else {
                        selectedInfo = result2.info
                        selectedEndpoint = result2.endpoint
                        selectedVersion = result2.version
                        roles = result2.roles
                        if (roles.isEmpty()) {
                            showMode(Mode.CREATE_ROLE)
                            binding.status.text = "该服务器还没有角色，请输入角色名创建"
                        } else {
                            showMode(Mode.ROLES)
                        }
                    }
                }
            }
            Mode.ROLES -> {
                if (position == 0) {
                    showMode(Mode.CREATE_ROLE)
                    return
                }
                val role = roles.getOrNull(position - 1) ?: return
                val current = session ?: return
                val server = selectedServer ?: return
                val info = selectedInfo ?: return
                val endpoint = selectedEndpoint ?: return
                try {
                    val account = NetEaseAccount(current, server.id,
                        info.name.ifEmpty { server.name }, endpoint.host, endpoint.port, role, selectedVersion)
                    Accounts.addAccount(account)
                    Accounts.setSelectedAccount(account)
                    UIManager.instance.accountUI.loadAccounts()
                    dismiss()
                } catch (e: Exception) {
                    binding.status.text = "添加账号失败：" + errorText(e)
                }
            }
            else -> Unit
        }
    }

    private fun setBusy(value: Boolean, status: String? = null) {
        busy = value
        binding.action.isEnabled = !value
        binding.back.isEnabled = !value
        binding.input.isEnabled = !value
        binding.password.isEnabled = !value
        binding.sendCode.isEnabled = !value
        binding.methodSwitch.isEnabled = !value
        if (status != null) {
            binding.status.text = status
        }
    }

    private fun errorText(error: Throwable?): String {
        if (error == null) return "未知错误"
        val message = error.message
        return if (message.isNullOrBlank()) error.javaClass.simpleName else message
    }

    private fun <T> submit(work: () -> T, done: (T?, Throwable?) -> Unit) {
        executor.execute {
            try {
                val result = work()
                main.post { if (isShowing) done(result, null) }
            } catch (t: Throwable) {
                main.post { if (isShowing) done(null, t) }
            }
        }
    }
}
