package com.lockphone.mail

import java.util.Properties
import javax.mail.Authenticator
import javax.mail.Message
import javax.mail.PasswordAuthentication
import javax.mail.Session
import javax.mail.Transport
import javax.mail.internet.InternetAddress
import javax.mail.internet.MimeMessage

/** SMTP 配置。authCode 是邮箱的「客户端授权码」，不是登录密码；由家长在设置页填写，不硬编码。 */
data class MailConfig(
    val enabled: Boolean,
    val senderEmail: String,
    val authCode: String,
    val recipient: String,
    /** 每日汇总发送的小时（0..23） */
    val dailyHour: Int,
) {
    val usable: Boolean
        get() = enabled && senderEmail.isNotBlank() && authCode.isNotBlank() && recipient.isNotBlank()
}

/**
 * 邮件发送（163 SMTP over SSL）。调用方负责放到 IO 线程。
 * 失败返回 Result.failure，由调用方决定重试——网络不通时不能让守护 tick 卡住。
 */
object MailSender {
    private const val SMTP_HOST = "smtp.163.com"
    private const val SMTP_PORT = "465"
    private const val CONNECT_TIMEOUT_MS = "20000"

    fun send(config: MailConfig, subject: String, body: String): Result<Unit> = runCatching {
        val props = Properties().apply {
            put("mail.smtp.host", SMTP_HOST)
            put("mail.smtp.port", SMTP_PORT)
            put("mail.smtp.auth", "true")
            put("mail.smtp.socketFactory.port", SMTP_PORT)
            put("mail.smtp.socketFactory.class", "javax.net.ssl.SSLSocketFactory")
            put("mail.smtp.ssl.enable", "true")
            put("mail.smtp.connectiontimeout", CONNECT_TIMEOUT_MS)
            put("mail.smtp.timeout", CONNECT_TIMEOUT_MS)
            put("mail.smtp.writetimeout", CONNECT_TIMEOUT_MS)
        }
        val session = Session.getInstance(
            props,
            object : Authenticator() {
                override fun getPasswordAuthentication() =
                    PasswordAuthentication(config.senderEmail, config.authCode)
            },
        )
        val message = MimeMessage(session).apply {
            setFrom(InternetAddress(config.senderEmail, "手机管控", "UTF-8"))
            setRecipients(Message.RecipientType.TO, InternetAddress.parse(config.recipient))
            setSubject(subject, "UTF-8")
            setText(body, "UTF-8")
        }
        Transport.send(message)
    }
}
