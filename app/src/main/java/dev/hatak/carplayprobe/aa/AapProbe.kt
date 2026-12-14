package dev.hatak.carplayprobe.aa

import android.content.Context
import dev.hatak.carplayprobe.LogBus
import java.net.InetSocketAddress
import java.net.Socket

/**
 * Desk probe of our own head unit against the phone's Android Auto (developer "head unit server" on
 * 127.0.0.1:5277): the version exchange, then the TLS handshake as far as our identity gets us.
 * DebugActivity `--ez aaprobe true`.
 */
object AapProbe {
    fun run(ctx: Context) {
        val s = try {
            Socket().apply { tcpNoDelay = true; soTimeout = 5000; connect(InetSocketAddress("127.0.0.1", 5277), 1500) }
        } catch (e: Exception) { LogBus.log("aaprobe: Android Auto head unit server not reachable on :5277 ($e)"); return }
        s.use { sock ->
            val out = sock.getOutputStream(); val inp = sock.getInputStream()
            AapFrame.write(out, AapFrame.Frame(0, AapFrame.BULK, AapFrame.msg(1, byteArrayOf(0, 1, 0, 1))))
            LogBus.log("aaprobe: sent version request 1.1")
            val f = AapFrame.read(inp)
            val id = AapFrame.u16(f.payload, 0)
            val body = f.payload.copyOfRange(2, f.payload.size)
            LogBus.log("aaprobe: got $f msg 0x%04x body %s".format(id, body.joinToString(" ") { "%02x".format(it) }))
            if (id == 2 && body.size >= 6)
                LogBus.log("aaprobe: phone speaks AAP ${AapFrame.u16(body, 0)}.${AapFrame.u16(body, 2)}, status ${AapFrame.u16(body, 4)} (0 = match)")

            val identity = HeadUnitStore.load(ctx)
            if (identity == null) { LogBus.log("aaprobe: no head-unit certificate imported — stopping before TLS"); return }
            LogBus.log("aaprobe: identity ${identity.describe()}")
            val tls = AapTls(identity)
            var toPhone = tls.handshakeStep(ByteArray(0))
            var rounds = 0
            while (!tls.handshakeDone && rounds++ < 10) {
                if (toPhone.isNotEmpty()) AapFrame.write(out, AapFrame.Frame(0, AapFrame.BULK, AapFrame.msg(3, toPhone)))
                val r = AapFrame.read(inp)
                val rid = AapFrame.u16(r.payload, 0)
                LogBus.log("aaprobe: handshake round $rounds: sent ${toPhone.size} B, got $r msg 0x%04x".format(rid))
                if (rid != 3) break
                toPhone = tls.handshakeStep(r.payload.copyOfRange(2, r.payload.size))
            }
            if (toPhone.isNotEmpty() && tls.handshakeDone) AapFrame.write(out, AapFrame.Frame(0, AapFrame.BULK, AapFrame.msg(3, toPhone)))
            LogBus.log(if (tls.handshakeDone) "aaprobe: TLS handshake done: ${tls.protocol} ${tls.cipherSuite}" else "aaprobe: TLS handshake not done")
        }
    }
}
