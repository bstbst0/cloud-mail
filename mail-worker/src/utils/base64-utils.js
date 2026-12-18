// Bounded linear base64 validation shared by native and web send routes.
// Matches exactly the alphabet/padding accepted by
// /^(?:[A-Za-z0-9+/]{4})*(?:[A-Za-z0-9+/]{2}==|[A-Za-z0-9+/]{3}=)?$/
// without a repeated group over the payload, which can exhaust the V8
// regex stack on multi-MiB attachments.
function isAlphabet(code) {
	return (code >= 65 && code <= 90) || (code >= 97 && code <= 122) || (code >= 48 && code <= 57) || code === 43 || code === 47;
}

function isValidBase64(str) {
	const len = str.length;
	if (len % 4 !== 0) return false;
	for (let i = 0; i < len; i++) {
		const code = str.charCodeAt(i);
		if (code === 61) {
			if (i < len - 2) return false;
			if (i === len - 2 && str.charCodeAt(len - 1) !== 61) return false;
		} else if (!isAlphabet(code)) {
			return false;
		}
	}
	return true;
}

export default { isValidBase64 };
