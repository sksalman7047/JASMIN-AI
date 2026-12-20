# JASMIN AI — ফোন দিয়ে সেটআপ

এটি Android source project + Node.js backend scaffold। এটি APK নয় এবং build/test করা হয়নি।

## তোমার ফোনে যা লাগবে
1. GitHub account
2. Backend hosting account (Node.js support; যেমন Render)
3. Gemini API key
4. ElevenLabs API key এবং তোমার পছন্দের Voice ID

## নিরাপত্তা
- API key কখনো Android app-এর মধ্যে বা GitHub-এ রাখবে না।
- Backend hosting-এর Environment Variables-এ `GEMINI_API_KEY` ও `ELEVENLABS_API_KEY` বসাবে।
- `ELEVENLABS_VOICE_ID` নিজের পছন্দমতো বদলাবে।
- এই ZIP-এ কোনো আসল API key নেই।

## পরবর্তী ধাপ
1. ZIP extract করে GitHub-এ নতুন repository তৈরি করে সব ফাইল upload করো।
2. Backend folder-কে hosting-এ deploy করো; Root Directory হবে `backend`।
3. Hosting dashboard-এর Environment Variables-এ `.env.example`-এর variables বসাও।
4. Deploy হওয়ার পর backend URL কপি করো।
5. `app/build.gradle.kts`-এ `JASMIN_API_BASE_URL`-এর placeholder-এ তোমার HTTPS backend URL বসিয়ে commit করো।
6. GitHub Actions-এর **Build Android APK** workflow চালাও।
7. Workflow শেষ হলে Artifacts থেকে APK download করে Android-এ install করো।

ফোনে GitHub website থেকেই repository upload ও workflow চালানো যায়। প্রথমবার একটু ধৈর্য লাগবে।

## এখনো অসম্পূর্ণ
- এটি production-ready নয়; authentication, user quotas, database-backed history, wake-word service এবং full voice UX এখনো যোগ/পরীক্ষা করা বাকি।
- `Hey Jasmin` always-on wake word Android background microphone restrictions-এর কারণে আলাদা করে implement ও device-এ test করতে হবে।
- APK build সফল হয়েছে—এমন দাবি করা হচ্ছে না।
