import {
  collection,
  doc,
  getDocs,
  onSnapshot,
  query,
  where,
  orderBy,
} from 'firebase/firestore';
import { db } from '../config/firebase';
import { API_BASE_URL } from '../config/api';

const BACKEND_API = `${API_BASE_URL}/api`;

export const paymentService = {
  // Record Customer Payment (via Node.js Backend)
  async recordPayment(
    contractId,
    amount,
    method = 'Cash',
    reference = '',
    performerName = 'Admin',
    role = 'RETAILER'
  ) {
    const res = await fetch(`${BACKEND_API}/payments`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({
        contractId,
        amount,
        method,
        reference,
        performerName,
        role,
      }),
    });

    const data = await res.json();
    if (!res.ok || !data.success) {
      throw new Error(data.message || 'Failed to record payment');
    }
    return data.data;
  },

  // Fetch Payments History
  async fetchPayments(retailerIdFilter = null) {
    try {
      let q = query(collection(db, 'payments'), orderBy('createdAt', 'desc'));
      if (retailerIdFilter) {
        q = query(collection(db, 'payments'), where('retailerId', '==', retailerIdFilter));
      }
      const snap = await getDocs(q);
      const list = [];
      snap.forEach((d) => list.push({ paymentId: d.id, ...d.data() }));
      return list;
    } catch (error) {
      console.warn('Fetch Payments Error:', error);
      return [];
    }
  },

  // Real-time listener for Payments
  subscribePayments(retailerIdFilter, callback) {
    try {
      let q = query(collection(db, 'payments'), orderBy('createdAt', 'desc'));
      if (retailerIdFilter) {
        q = query(collection(db, 'payments'), where('retailerId', '==', retailerIdFilter));
      }
      return onSnapshot(
        q,
        (snap) => {
          const list = [];
          snap.forEach((d) => list.push({ paymentId: d.id, ...d.data() }));
          callback(list);
        },
        (error) => {
          console.warn('Payments Subscription Warning:', error);
        }
      );
    } catch (error) {
      console.warn('Payments Subscription Error:', error);
      return () => {};
    }
  },
};
