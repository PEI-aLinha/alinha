<#-- Layout of every HTML e-mail: aLinha header, the message, a plain footer. Inline styles only (e-mail clients). -->
<#macro emailLayout>
<!doctype html>
<html lang="${locale.currentLanguageTag!'pt'}">
<head>
  <meta charset="utf-8">
  <meta name="viewport" content="width=device-width, initial-scale=1">
  <title>aLinha</title>
</head>
<body style="margin:0;padding:0;background:#f4f6f5;font-family:'Nunito Sans',Arial,sans-serif;color:#14211f;">
  <table role="presentation" width="100%" cellpadding="0" cellspacing="0" style="background:#f4f6f5;padding:32px 12px;">
    <tr><td align="center">
      <table role="presentation" width="100%" cellpadding="0" cellspacing="0" style="max-width:560px;background:#ffffff;border-radius:16px;overflow:hidden;">
        <tr><td style="background:#0b3b36;padding:22px 32px;">
          <span style="font-size:22px;font-weight:800;letter-spacing:-0.02em;color:#ffffff;">aLinha</span>
        </td></tr>
        <tr><td style="padding:28px 32px;font-size:15px;line-height:1.55;">
          <#nested>
        </td></tr>
        <tr><td style="padding:18px 32px 26px;border-top:1px solid #e3e8e6;font-size:13px;line-height:1.5;color:#5b6b68;">
          ${msg("alinhaEmailFooter")}
        </td></tr>
      </table>
    </td></tr>
  </table>
</body>
</html>
</#macro>
