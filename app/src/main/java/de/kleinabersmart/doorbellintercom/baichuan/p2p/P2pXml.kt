package de.kleinabersmart.doorbellintercom.baichuan.p2p

import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress

/**
 * Die XML-Nachrichten des P2P-Verbindungsaufbaus. Alle stecken in `<P2P><TYP>…</TYP></P2P>`,
 * ohne XML-Deklaration und ohne Leerraum, wie Neolink sie schreibt. Gelesen wird per Regex wie in
 * BcXml, ohne XML-Bibliothek.
 *
 * Nachrichtentypen und Felder aus Neolink (crates/core/src/bcudp/xml.rs, AGPL-3.0-or-later).
 */
internal object P2pXml {

    /** Wie Neolink; Reolink unterscheidet "MAC" und "WIN", ein Android-Wert ist nicht bekannt. */
    private const val OS = "MAC"

    private fun p2p(type: String, body: String) = "<P2P><$type>$body</$type></P2P>"
    private fun ipPort(tag: String, address: InetSocketAddress) =
        "<$tag><ip>${address.address.hostAddress}</ip><port>${address.port}</port></$tag>"

    /** Client → Reolink-Server (Port 9999): Wo sind Register- und Relay-Server dieser UID? */
    fun c2mQ(uid: String) = p2p("C2M_Q", "<uid>${escape(uid)}</uid><p>$OS</p>")

    /** Client → Register-Server: Verbindungswunsch anmelden. */
    fun c2rC(uid: String, client: InetSocketAddress, relay: InetSocketAddress, cid: Int) = p2p(
        "C2R_C",
        "<uid>${escape(uid)}</uid>${ipPort("cli", client)}${ipPort("relay", relay)}" +
            "<cid>$cid</cid><debug>false</debug><family>4</family><p>$OS</p><r>3</r>"
    )

    /** Client → Kamera (über das Relay, wenn [conn] "relay"): Verbindung aufbauen. */
    fun c2dT(sid: Int, conn: String, cid: Int) =
        p2p("C2D_T", "<sid>${sid.toUInt()}</sid><conn>$conn</conn><cid>$cid</cid><mtu>${BcUdp.MTU}</mtu>")

    /** Client → Kamera: Antwort auf deren D2C_T beim direkten Weg ("map"). */
    fun c2dA(sid: Int, conn: String, cid: Int, did: Int) = p2p(
        "C2D_A",
        "<sid>${sid.toUInt()}</sid><conn>$conn</conn><cid>$cid</cid><did>$did</did><mtu>${BcUdp.MTU}</mtu>"
    )

    /** Client → Register-Server: Verbindung steht. */
    fun c2rCfm(sid: Int, conn: String, cid: Int, did: Int) = p2p(
        "C2R_CFM",
        "<sid>${sid.toUInt()}</sid><conn>$conn</conn><rsp>0</rsp><cid>$cid</cid><did>$did</did>"
    )

    /** Client → Kamera: Lebenszeichen, hält die NAT-Zuordnung offen. */
    fun c2dHb(cid: Int, did: Int) = p2p("C2D_HB", "<cid>$cid</cid><did>$did</did>")

    /** Client → Kamera: Verbindung beenden. */
    fun c2dDisc(cid: Int, did: Int) = p2p("C2D_DISC", "<cid>$cid</cid><did>$did</did>")

    /** Typ der Nachricht, z. B. "M2C_Q_R", oder null. */
    fun type(xml: String): String? = TYPE.find(xml)?.groupValues?.get(1)

    /** Inhalt des ersten Elements [tag]; null, wenn es fehlt. */
    fun value(xml: String, tag: String): String? =
        Regex("<$tag>(.*?)</$tag>", RegexOption.DOT_MATCHES_ALL).find(xml)?.groupValues?.get(1)?.trim()

    fun int(xml: String, tag: String): Int? = value(xml, tag)?.let { it.toIntOrNull() ?: it.toLongOrNull()?.toInt() }

    /**
     * `<tag><ip>…</ip><port>…</port></tag>` als IPv4-Adresse. Null, wenn es fehlt oder ungültig ist
     * (Neolink valid_addr: Port ≠ 0, letzte Stelle der IP ≠ 0).
     */
    fun address(xml: String, tag: String): InetSocketAddress? {
        val inner = value(xml, tag) ?: return null
        val ip = value(inner, "ip") ?: return null
        val port = value(inner, "port")?.toIntOrNull() ?: return null
        if (port !in 1..65535 || !IPV4.matches(ip)) return null
        val address = InetAddress.getByName(ip) as? Inet4Address ?: return null
        if (address.address[3].toInt() == 0) return null
        return InetSocketAddress(address, port)
    }

    private fun escape(text: String) = text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")

    private val TYPE = Regex("<P2P>\\s*<([A-Z0-9_]+)>")
    private val IPV4 = Regex("""\d{1,3}\.\d{1,3}\.\d{1,3}\.\d{1,3}""")
}
