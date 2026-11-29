package com.limelight.local.wall

import com.limelight.R
import com.limelight.local.smb.SmbErrors
import com.limelight.local.smb.SmbException
import com.limelight.local.smb.SmbFailure
import com.limelight.local.smb.SmbPaths
import com.limelight.local.smb.SmbServerConfig
import com.limelight.local.stream.PhoneFormField
import com.limelight.local.stream.PhoneFormFieldKind
import com.limelight.local.stream.StringLookup

/**
 * The pure half of the SMB add/edit form: initial values, the phone form fields, turning what
 * was typed into a [SmbServerConfig], and the user-facing text for each [SmbFailure]. Kept out
 * of Compose so the JVM tests can pin it.
 */
internal object SmbFormLogic {
    const val KEY_NAME = "name"
    const val KEY_HOST = "host"
    const val KEY_SHARE = "share"
    const val KEY_SUBFOLDER = "subfolder"
    const val KEY_USER = "user"
    const val KEY_PASSWORD = "password"
    const val KEY_DOMAIN = "domain"
    const val KEY_GUEST = "guest"

    sealed interface Draft {
        /** A config ready to connect with; [SmbServerConfig.share] may still be blank (pick from a list). */
        data class Ready(val config: SmbServerConfig) : Draft
        data class Invalid(val message: String) : Draft
    }

    fun initialValues(existing: SmbServerConfig?, prefillHost: String?, suggestedName: String?): Map<String, String> =
        if (existing != null) {
            mapOf(
                KEY_NAME to existing.name,
                KEY_HOST to hostField(existing.host, existing.port),
                KEY_SHARE to existing.share,
                KEY_SUBFOLDER to existing.rootPath.removePrefix("/"),
                KEY_USER to if (existing.guest) "" else existing.user,
                KEY_PASSWORD to "",
                KEY_DOMAIN to if (existing.guest) "" else existing.domain,
                KEY_GUEST to existing.guest.toString(),
            )
        } else {
            mapOf(
                KEY_NAME to suggestedName?.trim().orEmpty(),
                KEY_HOST to prefillHost?.trim().orEmpty(),
                KEY_SHARE to "",
                KEY_SUBFOLDER to "",
                KEY_USER to "",
                KEY_PASSWORD to "",
                KEY_DOMAIN to "",
                KEY_GUEST to "false",
            )
        }

    fun hostField(host: String, port: Int): String =
        SmbPaths.formatHost(host) + if (port != SmbPaths.DEFAULT_PORT) ":$port" else ""

    /** The same fields as the headset form, for the phone page. Passwords are never prefilled. */
    fun phoneFields(values: Map<String, String>, isEditing: Boolean, strings: StringLookup): List<PhoneFormField> = listOf(
        PhoneFormField(
            key = KEY_NAME,
            kind = PhoneFormFieldKind.TEXT,
            label = strings.get(R.string.smb_field_name),
            placeholder = strings.get(R.string.smb_field_name_placeholder),
            initialValue = values[KEY_NAME].orEmpty(),
        ),
        PhoneFormField(
            key = KEY_HOST,
            kind = PhoneFormFieldKind.TEXT,
            label = strings.get(R.string.smb_field_host),
            required = true,
            placeholder = strings.get(R.string.smb_field_host_placeholder),
            initialValue = values[KEY_HOST].orEmpty(),
        ),
        PhoneFormField(
            key = KEY_SHARE,
            kind = PhoneFormFieldKind.TEXT,
            label = strings.get(R.string.smb_field_share),
            placeholder = strings.get(R.string.smb_field_share_placeholder),
            initialValue = values[KEY_SHARE].orEmpty(),
        ),
        PhoneFormField(
            key = KEY_SUBFOLDER,
            kind = PhoneFormFieldKind.TEXT,
            label = strings.get(R.string.smb_field_subfolder),
            placeholder = strings.get(R.string.smb_field_subfolder_placeholder),
            initialValue = values[KEY_SUBFOLDER].orEmpty(),
        ),
        PhoneFormField(
            key = KEY_USER,
            kind = PhoneFormFieldKind.TEXT,
            label = strings.get(R.string.smb_field_user),
            initialValue = values[KEY_USER].orEmpty(),
        ),
        PhoneFormField(
            key = KEY_PASSWORD,
            kind = PhoneFormFieldKind.PASSWORD,
            label = strings.get(R.string.smb_field_pass),
            placeholder = strings.get(
                if (isEditing) R.string.phone_form_password_keep_hint else R.string.phone_form_password_placeholder,
            ),
        ),
        PhoneFormField(
            key = KEY_DOMAIN,
            kind = PhoneFormFieldKind.TEXT,
            label = strings.get(R.string.smb_field_domain),
            initialValue = values[KEY_DOMAIN].orEmpty(),
        ),
        PhoneFormField(
            key = KEY_GUEST,
            kind = PhoneFormFieldKind.TOGGLE,
            label = strings.get(R.string.smb_field_guest),
            initialValue = values[KEY_GUEST].orEmpty(),
        ),
    )

    /**
     * Reads the form. The host field may carry a whole UNC path (`\\nas\share\sub`) or URL, so
     * share and subfolder come from it when their own fields are empty. An empty user name means
     * guest. Editing with an empty password keeps the saved one for the same account on the same
     * server; a saved password is never sent to another host, port or domain, so changing one of
     * those asks for the password again.
     */
    fun buildDraft(
        values: Map<String, String>,
        existing: SmbServerConfig?,
        newId: () -> String,
        strings: StringLookup,
    ): Draft {
        val parsed = SmbPaths.parseHostInput(values[KEY_HOST])
            ?: return Draft.Invalid(strings.get(R.string.smb_err_host_required))

        val shareField = values[KEY_SHARE].orEmpty().trim().replace('\\', '/').trim('/')
        val shareFromField = shareField.substringBefore('/')
        val pathFromShareField = shareField.substringAfter('/', "")
        val share = shareFromField.ifEmpty { parsed.share }
        val subfolder = SmbPaths.normalize(
            listOf(
                if (shareFromField.isEmpty()) parsed.path else "",
                pathFromShareField,
                values[KEY_SUBFOLDER].orEmpty().trim(),
            ).filter { it.isNotBlank() && it != "/" }.joinToString("/"),
        )

        var user = values[KEY_USER].orEmpty().trim()
        var domain = values[KEY_DOMAIN].orEmpty().trim()
        // Windows users often type DOMAIN\user
        if ('\\' in user) {
            if (domain.isEmpty()) domain = user.substringBefore('\\').trim()
            user = user.substringAfter('\\').trim()
        }
        val guest = values[KEY_GUEST].equals("true", ignoreCase = true) || user.isEmpty()
        var password = values[KEY_PASSWORD].orEmpty()
        if (password.isEmpty() && existing != null && !guest && !existing.guest && existing.user == user) {
            val sameServer = existing.host.equals(parsed.host, ignoreCase = true) && existing.port == parsed.port &&
                existing.domain.equals(domain, ignoreCase = true)
            if (!sameServer && existing.password.isNotEmpty()) {
                return Draft.Invalid(strings.get(R.string.smb_err_password_again))
            }
            password = existing.password
        }

        return Draft.Ready(
            SmbServerConfig(
                id = existing?.id ?: newId(),
                name = values[KEY_NAME].orEmpty().trim(),
                host = parsed.host,
                port = parsed.port,
                share = share,
                subfolder = subfolder,
                user = if (guest) "" else user,
                password = if (guest) "" else password,
                domain = if (guest) "" else domain,
                guest = guest,
            ),
        )
    }

    /** Sets the chosen share and, when the name was left empty, names the source after it. */
    fun withShare(cfg: SmbServerConfig, share: String): SmbServerConfig {
        val withShare = cfg.copy(share = share.trim())
        return if (withShare.name.isNotBlank()) withShare else withShare.copy(name = defaultName(withShare))
    }

    fun defaultName(cfg: SmbServerConfig): String =
        if (cfg.rootPath == "/") cfg.share.ifBlank { cfg.host } else SmbPaths.name(cfg.rootPath)

    fun failureOf(error: Throwable, guest: Boolean): SmbFailure =
        (error as? SmbException)?.failure ?: SmbErrors.classify(error, guest)

    /** One plain sentence per failure; [host] and [share] fill the ones that name them. */
    fun failureMessage(failure: SmbFailure, host: String, share: String, strings: StringLookup): String = when (failure) {
        SmbFailure.HOST_UNREACHABLE -> strings.get(R.string.smb_err_host_unreachable, host)
        SmbFailure.HOST_NOT_FOUND -> strings.get(R.string.smb_err_host_not_found, host)
        SmbFailure.AUTH_FAILED -> strings.get(R.string.smb_err_auth)
        SmbFailure.GUEST_REJECTED -> strings.get(R.string.smb_err_guest)
        SmbFailure.SHARE_NOT_FOUND -> strings.get(R.string.smb_err_share_not_found, share)
        SmbFailure.ACCESS_DENIED -> strings.get(R.string.smb_err_access_denied, share)
        SmbFailure.SMB1_ONLY -> strings.get(R.string.smb_err_smb1)
        SmbFailure.NOT_FOUND -> strings.get(R.string.smb_err_not_found)
        SmbFailure.FILE_IN_USE -> strings.get(R.string.smb_err_file_in_use)
        SmbFailure.TIMEOUT -> strings.get(R.string.smb_err_timeout)
        SmbFailure.CONNECTION_LOST, SmbFailure.SESSION_EXPIRED, SmbFailure.CANCELLED ->
            strings.get(R.string.smb_err_connection_lost)
        SmbFailure.PROTOCOL -> strings.get(R.string.smb_err_protocol)
    }

    fun failureMessage(error: Throwable, cfg: SmbServerConfig, strings: StringLookup): String =
        failureMessage(failureOf(error, cfg.guest), SmbPaths.formatHost(cfg.host), cfg.share, strings)
}
