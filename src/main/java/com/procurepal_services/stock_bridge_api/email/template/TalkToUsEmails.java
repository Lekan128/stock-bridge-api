package com.procurepal_services.stock_bridge_api.email.template;

import static com.procurepal_services.stock_bridge_api.email.template.EmailLayout.Detail;
import static com.procurepal_services.stock_bridge_api.email.template.EmailLayout.button;
import static com.procurepal_services.stock_bridge_api.email.template.EmailLayout.detailTable;
import static com.procurepal_services.stock_bridge_api.email.template.EmailLayout.page;
import static com.procurepal_services.stock_bridge_api.email.template.EmailLayout.paragraph;
import static com.procurepal_services.stock_bridge_api.email.template.EmailLayout.timestamp;

import com.procurepal_services.stock_bridge_api.email.EmailKind;
import com.procurepal_services.stock_bridge_api.email.EmailMessage;
import com.procurepal_services.stock_bridge_api.email.EmailNotificationService.TalkToUsAlert;
import java.util.ArrayList;
import java.util.List;

/** The team's copy of a Talk to us message (V124): the message first, then who and where, then the inbox. */
public final class TalkToUsEmails {

    private TalkToUsEmails() {
    }

    public static EmailMessage newMessage(List<String> to, TalkToUsAlert alert, String appBaseUrl) {
        String where = alert.pageLabel() == null ? "" : " on " + alert.pageLabel();
        String replyOn = "WHATSAPP".equals(alert.replyOn()) ? "WhatsApp " + alert.replyTo() : "Email " + alert.replyTo();
        List<Detail> details = new ArrayList<>();
        details.add(new Detail("From", alert.sender()));
        details.add(new Detail("Company", alert.companyName() + " (" + alert.businessId() + ")"));
        if (alert.pageLabel() != null) {
            details.add(new Detail("Page", alert.pageLabel()));
        }
        if (alert.branchName() != null) {
            details.add(new Detail("Branch", alert.branchName()));
        }
        details.add(new Detail("Reply on", replyOn));
        if (alert.photo()) {
            details.add(new Detail("Photo", "Sent with it: see it in Messages"));
        }
        details.add(new Detail("Sent", timestamp(alert.sentAt())));
        String inbox = appBaseUrl == null || appBaseUrl.isBlank() ? "" : appBaseUrl + "/admin/messages";
        String body = paragraph(alert.message())
                + detailTable(details)
                + paragraph("The promise is a reply within 2 hours. Mark it replied in Messages so the clock stops.")
                + (inbox.isBlank() ? "" : button("Open Messages", inbox));
        String text = alert.message() + "\n\n"
                + "From: " + alert.sender() + "\n"
                + "Company: " + alert.companyName() + " (" + alert.businessId() + ")\n"
                + (alert.pageLabel() == null ? "" : "Page: " + alert.pageLabel() + "\n")
                + (alert.branchName() == null ? "" : "Branch: " + alert.branchName() + "\n")
                + "Reply on: " + replyOn + "\n"
                + (alert.photo() ? "A photo came with it: see it in Messages.\n" : "")
                + "\nReply within 2 hours." + (inbox.isBlank() ? "" : " Messages: " + inbox) + "\n";
        return new EmailMessage(to, "Talk to us: " + alert.sender() + " at " + alert.companyName(),
                page("New message from Talk to us", alert.sender() + " at " + alert.companyName() + " wrote" + where + ".", body),
                text, EmailKind.TRANSACTIONAL);
    }
}
