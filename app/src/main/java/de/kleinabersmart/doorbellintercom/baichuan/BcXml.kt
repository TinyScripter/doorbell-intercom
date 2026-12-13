package de.kleinabersmart.doorbellintercom.baichuan

/**
 * XML-Vorlagen der Baichuan-Kommandos. Login, Extension und TalkConfig 1:1 aus reolink_aio
 * (baichuan/xmls.py, MIT); Preview und Snap nach Neolink (bc/xml.rs, AGPL-3.0-or-later),
 * siehe THIRD_PARTY_NOTICES.md.
 */
internal object BcXml {

    /** Erster Treffer von `<tag>…</tag>`; für die flachen Antworten der Kamera genügt das. */
    fun value(xml: String, tag: String): String? =
        Regex("<$tag>([^<]*)</$tag>").find(xml)?.groupValues?.get(1)

    fun login(userHash: String, passwordHash: String) = """<?xml version="1.0" encoding="UTF-8" ?>
<body>
<LoginUser version="1.1">
<userName>$userHash</userName>
<password>$passwordHash</password>
<userVer>1</userVer>
</LoginUser>
<LoginNet version="1.1">
<type>LAN</type>
<udpPort>0</udpPort>
</LoginNet>
</body>
"""

    fun channelExtension(channel: Int) = """<?xml version="1.0" encoding="UTF-8" ?>
<Extension version="1.1">
<channelId>$channel</channelId>
</Extension>
"""

    fun binaryExtension(channel: Int) = """<?xml version="1.0" encoding="UTF-8" ?>
<Extension version="1.1">
<channelId>$channel</channelId>
<binaryData>1</binaryData>
</Extension>
"""

    fun talkConfig(channel: Int, ability: BaichuanTalkClient.TalkAbility) = """<?xml version="1.0" encoding="UTF-8" ?>
<body>
<TalkConfig version="1.1">
<channelId>$channel</channelId>
<duplex>${ability.duplex}</duplex>
<audioStreamMode>${ability.audioStreamMode}</audioStreamMode>
<audioConfig>
<audioType>${ability.audioType}</audioType>
<sampleRate>${ability.sampleRate}</sampleRate>
<samplePrecision>${ability.samplePrecision}</samplePrecision>
<lengthPerEncoder>${ability.lengthPerEncoder}</lengthPerEncoder>
<soundTrack>${ability.soundTrack}</soundTrack>
</audioConfig>
</TalkConfig>
</body>
"""

    /** Start (mit [streamName]) bzw. Stopp (ohne) des Live-Streams. */
    fun preview(channel: Int, handle: Int, streamName: String?) = """<?xml version="1.0" encoding="UTF-8" ?>
<body>
<Preview version="1.1">
<channelId>$channel</channelId>
<handle>$handle</handle>
${if (streamName != null) "<streamType>$streamName</streamType>\n" else ""}</Preview>
</body>
"""

    fun snap(channel: Int, streamName: String) = """<?xml version="1.0" encoding="UTF-8" ?>
<body>
<Snap version="1.1">
<channelId>$channel</channelId>
<logicChannel>$channel</logicChannel>
<time>0</time>
<fullFrame>0</fullFrame>
<streamType>$streamName</streamType>
</Snap>
</body>
"""
}
