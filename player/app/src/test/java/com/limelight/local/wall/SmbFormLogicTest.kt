package com.limelight.local.wall

import com.limelight.R
import com.limelight.local.media.SourceKind
import com.limelight.local.smb.SmbException
import com.limelight.local.smb.SmbFailure
import com.limelight.local.smb.SmbServerConfig
import com.limelight.local.smb.SmbSetupException
import com.limelight.local.smb.SmbUnavailableException
import com.limelight.local.stream.PhoneFormFieldKind
import com.limelight.local.stream.XmlStringLookup
import com.limelight.local.wall.SmbFormLogic.KEY_DOMAIN
import com.limelight.local.wall.SmbFormLogic.KEY_GUEST
import com.limelight.local.wall.SmbFormLogic.KEY_HOST
import com.limelight.local.wall.SmbFormLogic.KEY_NAME
import com.limelight.local.wall.SmbFormLogic.KEY_PASSWORD
import com.limelight.local.wall.SmbFormLogic.KEY_SHARE
import com.limelight.local.wall.SmbFormLogic.KEY_SUBFOLDER
import com.limelight.local.wall.SmbFormLogic.KEY_USER
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.ConnectException

class SmbFormLogicTest {

    private val strings = XmlStringLookup

    private fun form(
        host: String,
        share: String = "",
        subfolder: String = "",
        user: String = "",
        password: String = "",
        domain: String = "",
        guest: Boolean = false,
        name: String = "",
    ) = mapOf(
        KEY_NAME to name, KEY_HOST to host, KEY_SHARE to share, KEY_SUBFOLDER to subfolder,
        KEY_USER to user, KEY_PASSWORD to password, KEY_DOMAIN to domain, KEY_GUEST to guest.toString(),
    )

    private fun ready(values: Map<String, String>, existing: SmbServerConfig? = null): SmbServerConfig {
        val d = SmbFormLogic.buildDraft(values, existing, { "smb-new" }, strings)
        return (d as SmbFormLogic.Draft.Ready).config
    }

    @Test
    fun aPlainHostWithAnAccount() {
        val c = ready(form("  nas.local ", share = "影视", user = "alice", password = " p w "))
        assertEquals("smb-new", c.id)
        assertEquals("nas.local", c.host)
        assertEquals(445, c.port)
        assertEquals("影视", c.share)
        assertEquals("/", c.rootPath)
        assertEquals("alice", c.user)
        assertEquals("passwords are kept exactly as typed", " p w ", c.password)
        assertFalse(c.guest)
    }

    @Test
    fun aUncPathOrUrlInTheHostFieldFillsShareAndSubfolder() {
        val unc = ready(form("\\\\192.168.1.20\\shares\\电影\\华语 2024"))
        assertEquals("192.168.1.20", unc.host)
        assertEquals("shares", unc.share)
        assertEquals("/电影/华语 2024", unc.rootPath)

        val url = ready(form("smb://bob@nas:4455/media/movies", subfolder = "4K"))
        assertEquals(4455, url.port)
        assertEquals("media", url.share)
        assertEquals("/movies/4K", url.rootPath)
        assertTrue("a user name in a URL is not taken as the account", url.guest)

        // A share typed in its own field wins over the one in the host field
        val own = ready(form("\\\\nas\\other\\x", share = "media/movies", subfolder = "/4K/"))
        assertEquals("media", own.share)
        assertEquals("/movies/4K", own.rootPath)

        val v6 = ready(form("[fe80::1]:4455", share = "s"))
        assertEquals("fe80::1", v6.host)
        assertEquals(4455, v6.port)
    }

    @Test
    fun anEmptyShareMeansPickFromTheList() {
        val c = ready(form("nas"))
        assertEquals("", c.share)
        assertEquals("NAS", SmbFormLogic.withShare(c.copy(name = "NAS"), "x").name)
        val picked = SmbFormLogic.withShare(c, " Media ")
        assertEquals("Media", picked.share)
        assertEquals("Media", picked.name)
        assertEquals("华语", SmbFormLogic.defaultName(picked.copy(subfolder = "/电影/华语")))
        assertEquals("nas", SmbFormLogic.defaultName(c))
    }

    @Test
    fun domainBackslashUserAndGuest() {
        val d = ready(form("nas", share = "s", user = "WORKGROUP\\bob", password = "x"))
        assertEquals("WORKGROUP", d.domain)
        assertEquals("bob", d.user)
        val keep = ready(form("nas", share = "s", user = "OTHER\\bob", domain = "CORP", password = "x"))
        assertEquals("CORP", keep.domain)
        assertEquals("bob", keep.user)

        val noUser = ready(form("nas", share = "s", password = "ignored", domain = "D"))
        assertTrue(noUser.guest)
        assertEquals("", noUser.password)
        assertEquals("", noUser.domain)

        val toggled = ready(form("nas", share = "s", user = "alice", password = "pw", guest = true))
        assertTrue(toggled.guest)
        assertEquals("", toggled.user)
        assertEquals("", toggled.password)
    }

    @Test
    fun editingWithAnEmptyPasswordKeepsItOnlyForTheSameAccount() {
        val existing = SmbServerConfig(id = "smb-1", name = "N", host = "nas", share = "s", user = "alice", password = "saved")
        val same = ready(form("nas", share = "s", user = "alice"), existing)
        assertEquals("smb-1", same.id)
        assertEquals("saved", same.password)
        assertEquals("", ready(form("nas", share = "s", user = "bob"), existing).password)
        assertEquals("new", ready(form("nas", share = "s", user = "alice", password = "new"), existing).password)
        val wasGuest = existing.copy(guest = true, user = "", password = "")
        assertEquals("", ready(form("nas", share = "s", user = "alice"), wasGuest).password)
    }

    @Test
    fun aSavedPasswordIsNeverSentToAnotherServer() {
        val existing = SmbServerConfig(id = "smb-1", name = "N", host = "nas-box", share = "s", user = "alice", password = "saved", domain = "WG")
        val again = SmbFormLogic.Draft.Invalid(strings.get(R.string.smb_err_password_again))
        // Another host, port or domain with the password left empty: asked again, nothing saved
        for (values in listOf(
            form("192.168.1.20", share = "s", user = "alice", domain = "WG"),
            form("other-nas", share = "s", user = "alice", domain = "WG"),
            form("nas-box:4455", share = "s", user = "alice", domain = "WG"),
            form("nas-box", share = "s", user = "alice", domain = "HOME"),
            form("nas-box", share = "s", user = "HOME\\alice"),
        )) {
            assertEquals(values.toString(), again, SmbFormLogic.buildDraft(values, existing, { "smb-new" }, strings))
        }
        // The same server spelt differently, or another share or folder on it: kept
        assertEquals("saved", ready(form("NAS-BOX", share = "s", user = "alice", domain = "wg"), existing).password)
        assertEquals("saved", ready(form("\\\\nas-box\\other\\sub", user = "WG\\alice"), existing).password)
        assertEquals("saved", ready(form("nas-box:445", share = "电影", user = "alice", domain = "WG"), existing).password)
        // A new password typed with the new host is simply used
        assertEquals("typed", ready(form("192.168.1.20", share = "s", user = "alice", password = "typed", domain = "WG"), existing).password)
        // An account saved without a password has nothing to leak
        val noPassword = existing.copy(password = "")
        assertEquals("", ready(form("192.168.1.20", share = "s", user = "alice", domain = "WG"), noPassword).password)
        // Guest to guest needs no password at all
        val guest = existing.copy(guest = true, user = "", password = "")
        assertTrue(ready(form("192.168.1.20", share = "s"), guest).guest)
        assertTrue(again.message.contains("密码"))
    }

    @Test
    fun aMissingOrBrokenHostIsReportedNotSaved() {
        for (bad in listOf("", "   ", "my nas", "\\\\", "smb://")) {
            val d = SmbFormLogic.buildDraft(form(bad), null, { "smb-new" }, strings)
            assertEquals(bad, SmbFormLogic.Draft.Invalid(strings.get(R.string.smb_err_host_required)), d)
        }
    }

    @Test
    fun initialValuesNeverPrefillThePassword() {
        val existing = SmbServerConfig(
            id = "smb-1", name = "客厅 NAS", host = "fe80::1", port = 4455, share = "影视",
            subfolder = "/电影", user = "alice", password = "saved", domain = "WG",
        )
        val v = SmbFormLogic.initialValues(existing, null, null)
        assertEquals("[fe80::1]:4455", v[KEY_HOST])
        assertEquals("电影", v[KEY_SUBFOLDER])
        assertEquals("", v[KEY_PASSWORD])
        assertEquals("alice", v[KEY_USER])
        assertEquals("WG", v[KEY_DOMAIN])
        // Round trip: saving the untouched form gives back the same source
        assertEquals(existing, ready(v, existing))

        val fresh = SmbFormLogic.initialValues(null, " nas-box.local ", " nas-box ")
        assertEquals("nas-box.local", fresh[KEY_HOST])
        assertEquals("nas-box", fresh[KEY_NAME])
        assertEquals("false", fresh[KEY_GUEST])
        assertEquals("nas", SmbFormLogic.hostField("nas", 445))

        val fields = SmbFormLogic.phoneFields(v, isEditing = true, strings)
        assertEquals(
            listOf(KEY_NAME, KEY_HOST, KEY_SHARE, KEY_SUBFOLDER, KEY_USER, KEY_PASSWORD, KEY_DOMAIN, KEY_GUEST),
            fields.map { it.key },
        )
        val pw = fields.single { it.key == KEY_PASSWORD }
        assertEquals(PhoneFormFieldKind.PASSWORD, pw.kind)
        assertEquals("", pw.initialValue)
        assertEquals(strings.get(R.string.phone_form_password_keep_hint), pw.placeholder)
        assertEquals(PhoneFormFieldKind.TOGGLE, fields.single { it.key == KEY_GUEST }.kind)
        assertTrue(fields.single { it.key == KEY_HOST }.required)
        assertEquals(
            strings.get(R.string.phone_form_password_placeholder),
            SmbFormLogic.phoneFields(fresh, isEditing = false, strings).single { it.key == KEY_PASSWORD }.placeholder,
        )
    }

    @Test
    fun everyFailureHasItsOwnSentence() {
        val messages = SmbFailure.values().associateWith { SmbFormLogic.failureMessage(it, "nas.local", "影视", strings) }
        assertTrue(messages.getValue(SmbFailure.HOST_UNREACHABLE).contains("nas.local"))
        assertTrue(messages.getValue(SmbFailure.HOST_NOT_FOUND).contains("nas.local"))
        assertTrue(messages.getValue(SmbFailure.HOST_NOT_FOUND).contains("IP"))
        assertTrue(messages.getValue(SmbFailure.SHARE_NOT_FOUND).contains("「影视」"))
        assertTrue(messages.getValue(SmbFailure.ACCESS_DENIED).contains("「影视」"))
        assertTrue(messages.getValue(SmbFailure.SMB1_ONLY).contains("SMB1"))
        // The five validation outcomes the form must tell apart
        val distinct = listOf(
            SmbFailure.HOST_UNREACHABLE, SmbFailure.HOST_NOT_FOUND, SmbFailure.AUTH_FAILED, SmbFailure.GUEST_REJECTED,
            SmbFailure.SHARE_NOT_FOUND, SmbFailure.ACCESS_DENIED, SmbFailure.SMB1_ONLY,
        ).map(messages::getValue)
        assertEquals(distinct.size, distinct.toSet().size)
        assertTrue(messages.values.none { it.isBlank() || it.contains("Exception") })

        val cfg = SmbServerConfig(id = "smb-1", name = "N", host = "fe80::1", share = "s")
        assertEquals(
            SmbFormLogic.failureMessage(SmbFailure.HOST_UNREACHABLE, "[fe80::1]", "s", strings),
            SmbFormLogic.failureMessage(ConnectException("refused"), cfg, strings),
        )
        assertEquals(SmbFailure.ACCESS_DENIED, SmbFormLogic.failureOf(SmbException(SmbFailure.ACCESS_DENIED, "x"), false))
        // A name that resolves nowhere says so, instead of "cannot connect"
        assertEquals(
            strings.get(R.string.smb_err_host_not_found, "nas-typo.local"),
            SmbFormLogic.failureMessage(java.net.UnknownHostException("nas-typo.local"), cfg.copy(host = "nas-typo.local"), strings),
        )
    }

    @Test
    fun theHostPlaceholderIsAnAddressThatWorks() {
        // A .local name now resolves (mDNS), so the hint may show one; no smb:// or UNC prefix
        val hint = SmbFormLogic.phoneFields(SmbFormLogic.initialValues(null, null, null), isEditing = false, strings)
            .single { it.key == KEY_HOST }.placeholder
        assertEquals(strings.get(R.string.smb_field_host_placeholder), hint)
        for (example in hint!!.split(" 或 ")) {
            val parsed = com.limelight.local.smb.SmbPaths.parseHostInput(example)
            assertEquals(example, example.trim(), parsed?.host)
        }
    }

    @Test
    fun theWallShowsTheSameSentencesWithTheRightActions() {
        val setup = SourceErrorDispatcher.dispatch(
            SmbSetupException(SmbFailure.SHARE_NOT_FOUND, "x", host = "nas", share = "影视"),
            SourceKind.SMB, "客厅 NAS", strings,
        )
        assertEquals(strings.get(R.string.smb_err_share_not_found, "影视"), setup.message)
        assertEquals(strings.get(R.string.smb_setup_hint), setup.hint)
        assertEquals(SourceErrorActionKind.CHECK_SETTINGS, setup.primary.kind)
        assertFalse(setup.danger)

        val offline = SourceErrorDispatcher.dispatch(
            SmbUnavailableException(SmbFailure.HOST_UNREACHABLE, "x", host = "nas"),
            SourceKind.SMB, "客厅 NAS", strings, inPlaybackContext = true,
        )
        assertEquals(strings.get(R.string.smb_err_host_unreachable, "nas"), offline.message)
        assertTrue(offline.danger)
        assertEquals(SourceErrorActionKind.RETRY, offline.primary.kind)
        assertEquals(SourceErrorActionKind.CHECK_SETTINGS, offline.secondary?.kind)

        // Without a host (a source removed meanwhile) the source name stands in
        val unnamed = SourceErrorDispatcher.dispatch(
            SmbUnavailableException(SmbFailure.HOST_UNREACHABLE, "x"),
            SourceKind.SMB, "客厅 NAS", strings,
        )
        assertTrue(unnamed.message.contains("客厅 NAS"))
    }
}
