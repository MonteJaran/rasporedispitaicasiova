<?php
session_start();

require_once __DIR__ . '/../includes/mailer.php';

header('Content-Type: application/json');

function generateVerificationCode($length = 6) {
    $characters = '0123456789';
    $code = '';
    for ($i = 0; $i < $length; $i++) {
        $code .= $characters[rand(0, strlen($characters) - 1)];
    }
    return $code;
}

function sendVerificationEmail($emailAddress, $verificationCode) {
    return send_local_mail(
        $emailAddress,
        'Email Verification',
        "Your email verification code is: $verificationCode"
    );
}

// Handle sending verification code
if ($_SERVER['REQUEST_METHOD'] === 'POST' && isset($_POST['action']) && $_POST['action'] === 'send_code') {
    $email = trim($_POST['email'] ?? '');
    
    if (empty($email) || !filter_var($email, FILTER_VALIDATE_EMAIL)) {
        echo json_encode(['success' => false, 'message' => 'Invalid email address']);
        exit;
    }
    
    $verificationCode = generateVerificationCode();
    
    // Store code and email in session
    $_SESSION['verification_code'] = $verificationCode;
    $_SESSION['verification_email'] = $email;
    $_SESSION['verification_time'] = time();
    
    if (sendVerificationEmail($email, $verificationCode)) {
        echo json_encode(['success' => true, 'message' => 'Verification code sent']);
    } else {
        echo json_encode(['success' => false, 'message' => 'Failed to send email']);
    }
    exit;
}

// Handle verifying code
if ($_SERVER['REQUEST_METHOD'] === 'POST' && isset($_POST['action']) && $_POST['action'] === 'verify_code') {
    $code = trim($_POST['code'] ?? '');
    $email = trim($_POST['email'] ?? '');
    
    if (empty($code) || empty($email)) {
        echo json_encode(['success' => false, 'message' => 'Code and email are required']);
        exit;
    }
    
    // Check if code exists in session and matches
    if (isset($_SESSION['verification_code']) && 
        isset($_SESSION['verification_email']) &&
        $_SESSION['verification_code'] === $code &&
        $_SESSION['verification_email'] === $email) {
        
        // Check if code is not expired (10 minutes)
        if (isset($_SESSION['verification_time']) && (time() - $_SESSION['verification_time']) < 600) {
            // Mark as verified
            $_SESSION['email_verified'] = true;
            echo json_encode(['success' => true, 'message' => 'Code verified']);
        } else {
            echo json_encode(['success' => false, 'message' => 'Code expired']);
        }
    } else {
        echo json_encode(['success' => false, 'message' => 'Invalid code']);
    }
    exit;
}

echo json_encode(['success' => false, 'message' => 'Invalid request']);
?>
