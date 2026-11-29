from argon2 import PasswordHasher
from argon2.exceptions import VerifyMismatchError

ARGON2_MEMORY_KIB = 19 * 1024
ARGON2_PASSES = 2
ARGON2_PARALLELISM = 1
MAX_PASSWORD_LENGTH = 128
MAX_LOGIN_EMAIL_LENGTH = 254

password_hasher = PasswordHasher(
    memory_cost=ARGON2_MEMORY_KIB, time_cost=ARGON2_PASSES, parallelism=ARGON2_PARALLELISM
)


def normalize_email(email: str) -> str:
    local, separator, domain = email.strip().rpartition("@")
    return f"{local}@{domain.lower()}" if separator else domain


def hash_password(password: str) -> str:
    return password_hasher.hash(password)


def verify_password(password_hash: str, password: str) -> bool:
    try:
        return password_hasher.verify(password_hash, password)
    except VerifyMismatchError:
        return False
