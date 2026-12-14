package com.dubbo.cast;

/**
 * UPnP/DLNA 的静态 XML：设备描述、三个服务的 SCPD、SOAP 信封。
 * 全部为常量拼接，避免依赖任何 XML 库（Android 4.4 上最稳）。
 */
final class Xml {

    static final String AVT = "urn:schemas-upnp-org:service:AVTransport:1";
    static final String RCS = "urn:schemas-upnp-org:service:RenderingControl:1";
    static final String CMS = "urn:schemas-upnp-org:service:ConnectionManager:1";
    static final String DEVICE = "urn:schemas-upnp-org:device:MediaRenderer:1";

    private Xml() {
    }

    /** 设备描述，friendlyName 就是手机上会看到的名字 */
    static String device(String friendlyName, String udn) {
        return "<?xml version=\"1.0\" encoding=\"utf-8\"?>\n"
                + "<root xmlns=\"urn:schemas-upnp-org:device-1-0\">"
                + "<specVersion><major>1</major><minor>0</minor></specVersion>"
                + "<device>"
                + "<deviceType>" + DEVICE + "</deviceType>"
                + "<friendlyName>" + esc(friendlyName) + "</friendlyName>"
                + "<manufacturer>LocalCast</manufacturer>"
                + "<manufacturerURL>http://127.0.0.1/</manufacturerURL>"
                + "<modelDescription>无广告本地投屏接收端</modelDescription>"
                + "<modelName>LocalCast</modelName>"
                + "<modelNumber>1.0</modelNumber>"
                + "<serialNumber>0001</serialNumber>"
                + "<UDN>" + udn + "</UDN>"
                + "<dlna:X_DLNADOC xmlns:dlna=\"urn:schemas-dlna-org:device-1-0\">DMR-1.50</dlna:X_DLNADOC>"
                + "<serviceList>"
                + svc(AVT, "urn:upnp-org:serviceId:AVTransport", "/AVTransport.xml", "/control/AVTransport", "/event/AVTransport")
                + svc(RCS, "urn:upnp-org:serviceId:RenderingControl", "/RenderingControl.xml", "/control/RenderingControl", "/event/RenderingControl")
                + svc(CMS, "urn:upnp-org:serviceId:ConnectionManager", "/ConnectionManager.xml", "/control/ConnectionManager", "/event/ConnectionManager")
                + "</serviceList>"
                + "</device></root>";
    }

    private static String svc(String type, String id, String scpd, String ctrl, String evt) {
        return "<service><serviceType>" + type + "</serviceType>"
                + "<serviceId>" + id + "</serviceId>"
                + "<SCPDURL>" + scpd + "</SCPDURL>"
                + "<controlURL>" + ctrl + "</controlURL>"
                + "<eventSubURL>" + evt + "</eventSubURL></service>";
    }

    static String avTransportScpd() {
        return scpdHead()
                + action("SetAVTransportURI", in("InstanceID", "A_ARG_TYPE_InstanceID"), in("CurrentURI", "AVTransportURI"), in("CurrentURIMetaData", "AVTransportURIMetaData"))
                + action("SetNextAVTransportURI", in("InstanceID", "A_ARG_TYPE_InstanceID"), in("NextURI", "NextAVTransportURI"), in("NextURIMetaData", "NextAVTransportURIMetaData"))
                + action("GetMediaInfo", in("InstanceID", "A_ARG_TYPE_InstanceID"),
                out("NrTracks", "NumberOfTracks"), out("MediaDuration", "CurrentMediaDuration"),
                out("CurrentURI", "AVTransportURI"), out("CurrentURIMetaData", "AVTransportURIMetaData"),
                out("NextURI", "NextAVTransportURI"), out("NextURIMetaData", "NextAVTransportURIMetaData"),
                out("PlayMedium", "PlaybackStorageMedium"), out("RecordMedium", "RecordStorageMedium"),
                out("WriteStatus", "RecordMediumWriteStatus"))
                + action("GetTransportInfo", in("InstanceID", "A_ARG_TYPE_InstanceID"),
                out("CurrentTransportState", "TransportState"), out("CurrentTransportStatus", "TransportStatus"),
                out("CurrentSpeed", "TransportPlaySpeed"))
                + action("GetPositionInfo", in("InstanceID", "A_ARG_TYPE_InstanceID"),
                out("Track", "CurrentTrack"), out("TrackDuration", "CurrentTrackDuration"),
                out("TrackMetaData", "CurrentTrackMetaData"), out("TrackURI", "CurrentTrackURI"),
                out("RelTime", "RelativeTimePosition"), out("AbsTime", "AbsoluteTimePosition"),
                out("RelCount", "RelativeCounterPosition"), out("AbsCount", "AbsoluteCounterPosition"))
                + action("GetDeviceCapabilities", in("InstanceID", "A_ARG_TYPE_InstanceID"),
                out("PlayMedia", "PossiblePlaybackStorageMedia"), out("RecMedia", "PossibleRecordStorageMedia"),
                out("RecQualityModes", "PossibleRecordQualityModes"))
                + action("GetTransportSettings", in("InstanceID", "A_ARG_TYPE_InstanceID"),
                out("PlayMode", "CurrentPlayMode"), out("RecQualityMode", "CurrentRecordQualityMode"))
                + action("GetCurrentTransportActions", in("InstanceID", "A_ARG_TYPE_InstanceID"),
                out("Actions", "CurrentTransportActions"))
                + action("Stop", in("InstanceID", "A_ARG_TYPE_InstanceID"))
                + action("Play", in("InstanceID", "A_ARG_TYPE_InstanceID"), in("Speed", "TransportPlaySpeed"))
                + action("Pause", in("InstanceID", "A_ARG_TYPE_InstanceID"))
                + action("Seek", in("InstanceID", "A_ARG_TYPE_InstanceID"), in("Unit", "A_ARG_TYPE_SeekMode"), in("Target", "A_ARG_TYPE_SeekTarget"))
                + action("Next", in("InstanceID", "A_ARG_TYPE_InstanceID"))
                + action("Previous", in("InstanceID", "A_ARG_TYPE_InstanceID"))
                + vars(
                ev("TransportState", "string", true),
                ev("TransportStatus", "string", false),
                ev("CurrentTransportActions", "string", false),
                ev("PlaybackStorageMedium", "string", false),
                ev("RecordStorageMedium", "string", false),
                ev("PossiblePlaybackStorageMedia", "string", false),
                ev("PossibleRecordStorageMedia", "string", false),
                ev("RecordMediumWriteStatus", "string", false),
                ev("CurrentRecordQualityMode", "string", false),
                ev("PossibleRecordQualityModes", "string", false),
                ev("NumberOfTracks", "ui4", false),
                ev("CurrentTrack", "ui4", false),
                ev("CurrentTrackDuration", "string", false),
                ev("CurrentMediaDuration", "string", false),
                ev("CurrentTrackMetaData", "string", false),
                ev("CurrentTrackURI", "string", false),
                ev("AVTransportURI", "string", false),
                ev("AVTransportURIMetaData", "string", false),
                ev("NextAVTransportURI", "string", false),
                ev("NextAVTransportURIMetaData", "string", false),
                ev("RelativeTimePosition", "string", false),
                ev("AbsoluteTimePosition", "string", false),
                ev("RelativeCounterPosition", "i4", false),
                ev("AbsoluteCounterPosition", "i4", false),
                ev("CurrentPlayMode", "string", false),
                ev("TransportPlaySpeed", "string", false),
                ev("A_ARG_TYPE_SeekMode", "string", false),
                ev("A_ARG_TYPE_SeekTarget", "string", false),
                ev("LastChange", "string", true),
                ev("A_ARG_TYPE_InstanceID", "ui4", false))
                + scpdTail();
    }

    static String renderingScpd() {
        return scpdHead()
                + action("ListPresets", in("InstanceID", "A_ARG_TYPE_InstanceID"), out("CurrentPresetNameList", "PresetNameList"))
                + action("SelectPreset", in("InstanceID", "A_ARG_TYPE_InstanceID"), in("PresetName", "A_ARG_TYPE_PresetName"))
                + action("GetMute", in("InstanceID", "A_ARG_TYPE_InstanceID"), in("Channel", "A_ARG_TYPE_Channel"), out("CurrentMute", "Mute"))
                + action("SetMute", in("InstanceID", "A_ARG_TYPE_InstanceID"), in("Channel", "A_ARG_TYPE_Channel"), in("DesiredMute", "Mute"))
                + action("GetVolume", in("InstanceID", "A_ARG_TYPE_InstanceID"), in("Channel", "A_ARG_TYPE_Channel"), out("CurrentVolume", "Volume"))
                + action("SetVolume", in("InstanceID", "A_ARG_TYPE_InstanceID"), in("Channel", "A_ARG_TYPE_Channel"), in("DesiredVolume", "Volume"))
                + vars(
                ev("LastChange", "string", true),
                ev("PresetNameList", "string", false),
                ev("Mute", "boolean", false),
                ev("Volume", "ui2", false),
                ev("A_ARG_TYPE_Channel", "string", false),
                ev("A_ARG_TYPE_InstanceID", "ui4", false),
                ev("A_ARG_TYPE_PresetName", "string", false))
                + scpdTail();
    }

    static String connectionScpd() {
        return scpdHead()
                + action("GetProtocolInfo", out("Source", "SourceProtocolInfo"), out("Sink", "SinkProtocolInfo"))
                + action("GetCurrentConnectionIDs", out("ConnectionIDs", "CurrentConnectionIDs"))
                + action("GetCurrentConnectionInfo", in("ConnectionID", "A_ARG_TYPE_ConnectionID"),
                out("RcsID", "A_ARG_TYPE_RcsID"), out("AVTransportID", "A_ARG_TYPE_AVTransportID"),
                out("ProtocolInfo", "A_ARG_TYPE_ProtocolInfo"), out("PeerConnectionManager", "A_ARG_TYPE_ConnectionManager"),
                out("PeerConnectionID", "A_ARG_TYPE_ConnectionID"), out("Direction", "A_ARG_TYPE_Direction"),
                out("Status", "A_ARG_TYPE_ConnectionStatus"))
                + vars(
                ev("SourceProtocolInfo", "string", true),
                ev("SinkProtocolInfo", "string", true),
                ev("CurrentConnectionIDs", "string", true),
                ev("A_ARG_TYPE_ConnectionStatus", "string", false),
                ev("A_ARG_TYPE_ConnectionManager", "string", false),
                ev("A_ARG_TYPE_Direction", "string", false),
                ev("A_ARG_TYPE_ProtocolInfo", "string", false),
                ev("A_ARG_TYPE_ConnectionID", "i4", false),
                ev("A_ARG_TYPE_AVTransportID", "i4", false),
                ev("A_ARG_TYPE_RcsID", "i4", false))
                + scpdTail();
    }

    // ---- SCPD 拼装辅助 ----

    private static String scpdHead() {
        return "<?xml version=\"1.0\" encoding=\"utf-8\"?>\n"
                + "<scpd xmlns=\"urn:schemas-upnp-org:service-1-0\">"
                + "<specVersion><major>1</major><minor>0</minor></specVersion><actionList>";
    }

    private static String scpdTail() {
        return "</serviceStateTable></scpd>";
    }

    private static String action(String name, String... args) {
        StringBuilder sb = new StringBuilder("<action><name>" + name + "</name><argumentList>");
        for (String a : args) {
            sb.append(a);
        }
        return sb.append("</argumentList></action>").toString();
    }

    private static String in(String name, String var) {
        return arg(name, "in", var);
    }

    private static String out(String name, String var) {
        return arg(name, "out", var);
    }

    private static String arg(String name, String dir, String var) {
        return "<argument><name>" + name + "</name><direction>" + dir + "</direction>"
                + "<relatedStateVariable>" + var + "</relatedStateVariable></argument>";
    }

    private static String ev(String name, String type, boolean evented) {
        return "<stateVariable sendEvents=\"" + (evented ? "yes" : "no") + "\"><name>" + name + "</name>"
                + "<dataType>" + type + "</dataType></stateVariable>";
    }

    private static String vars(String... defs) {
        StringBuilder sb = new StringBuilder("</actionList><serviceStateTable>");
        for (String d : defs) {
            sb.append(d);
        }
        return sb.toString();
    }

    // ---- SOAP ----

    static String soapOk(String service, String action) {
        return soapOk(service, action, "");
    }

    static String soapOk(String service, String action, String inner) {
        return "<?xml version=\"1.0\" encoding=\"utf-8\"?>\n"
                + "<s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\" "
                + "s:encodingStyle=\"http://schemas.xmlsoap.org/soap/encoding/\">"
                + "<s:Body><u:" + action + "Response xmlns:u=\"" + service + "\">"
                + inner
                + "</u:" + action + "Response></s:Body></s:Envelope>";
    }

    static String soapFault(int code, String desc) {
        return "<?xml version=\"1.0\" encoding=\"utf-8\"?>\n"
                + "<s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\" "
                + "s:encodingStyle=\"http://schemas.xmlsoap.org/soap/encoding/\">"
                + "<s:Body><s:Fault><faultcode>s:Client</faultcode><faultstring>UPnPError</faultstring>"
                + "<detail><UPnPError xmlns=\"urn:schemas-upnp-org:control-1-0\">"
                + "<errorCode>" + code + "</errorCode><errorDescription>" + esc(desc) + "</errorDescription>"
                + "</UPnPError></detail></s:Fault></s:Body></s:Envelope>";
    }

    static String esc(String s) {
        if (s == null) {
            return "";
        }
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
                .replace("\"", "&quot;").replace("'", "&apos;");
    }

    static String unesc(String s) {
        if (s == null) {
            return "";
        }
        return s.replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"")
                .replace("&apos;", "'").replace("&amp;", "&");
    }
}
