# Include in the site's HTTPS server block, replacing its old /api/auth/login location.
location = /api/auth/login {
    limit_req zone=coinscope_login burst=6 nodelay;
    limit_req_status 429;
    access_log /var/log/nginx/coinscope-login.log coinscope_login_summary;
    # Keep the backend's Retry-After for failed-password cooldowns.
    proxy_intercept_errors off;
    error_page 429 = @coinscope_login_limited;
    include /etc/nginx/coinscope-api.inc;
}

location @coinscope_login_limited {
    access_log /var/log/nginx/coinscope-login.log coinscope_login_summary;
    default_type application/problem+json;
    # One slot recovers in 7.5s at the existing 8r/m rate, rounded up.
    add_header Retry-After 8 always;
    add_header X-Login-Limit-Scope edge always;
    add_header Cache-Control no-store always;
    add_header Strict-Transport-Security "max-age=31536000; includeSubDomains" always;
    add_header X-Content-Type-Options nosniff always;
    add_header X-Frame-Options DENY always;
    add_header Content-Security-Policy "default-src 'none'; frame-ancestors 'none'" always;
    return 429 '{"status":429,"detail":"登录请求过于频繁，请稍后重试。"}';
}
