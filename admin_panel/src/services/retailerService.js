import {
  collection,
  doc,
  getDocs,
  setDoc,
  updateDoc,
  onSnapshot,
  runTransaction,
  serverTimestamp,
  query,
  orderBy,
} from 'firebase/firestore';
import { API_BASE_URL } from '../config/api';

const BACKEND_API = `${API_BASE_URL}/api`;

export const retailerService = {
  // Fetch all retailers
  async fetchRetailers() {
    try {
      const q = query(collection(db, 'retailers'), orderBy('businessName', 'asc'));
      const snap = await getDocs(q);
      const list = [];
      snap.forEach((d) => list.push({ id: d.id, ...d.data() }));
      return list;
    } catch (error) {
      console.warn('Firestore Fetch Retailers Error:', error);
      return [];
    }
  },

  // Real-time listener for retailers
  subscribeRetailers(callback) {
    try {
      const q = query(collection(db, 'retailers'), orderBy('businessName', 'asc'));
      return onSnapshot(
        q,
        (snap) => {
          const list = [];
          snap.forEach((d) => list.push({ id: d.id, ...d.data() }));
          callback(list);
        },
        (error) => {
          console.warn('Retailers Subscription Warning:', error);
        }
      );
    } catch (error) {
      console.warn('Retailers Subscription Error:', error);
      return () => {};
    }
  },

  // Create new Retailer
  async createRetailer(data, performerName = 'Super Admin') {
    try {
      const retailerId = data.id || `RET-${Math.floor(100 + Math.random() * 900)}`;
      const newRetailer = {
        id: retailerId,
        businessName: data.businessName,
        ownerName: data.ownerName,
        email: data.email,
        phone: data.phone,
        address: data.address || '',
        city: data.city,
        credits: parseInt(data.initialCredits || data.credits, 10) || 0,
        activeDevicesCount: 0,
        totalEnrolled: 0,
        totalSpent: (parseInt(data.initialCredits || data.credits, 10) || 0) * 1000,
        status: data.status || 'ACTIVE',
        password: data.password || data.initialPassword || 'Retailer@12345',
        createdAt: new Date().toISOString().split('T')[0],
        timestamp: serverTimestamp(),
      };

      try {
        await fetch(`${BACKEND_API}/retailers`, {
          method: 'POST',
          headers: { 'Content-Type': 'application/json' },
          body: JSON.stringify(newRetailer),
        });
      } catch (_) {}

      await setDoc(doc(db, 'retailers', retailerId), newRetailer);

      // Audit Log
      await auditService.addLog({
        performer: performerName,
        role: 'SUPER_ADMIN',
        action: 'CREATE_RETAILER',
        target: `${data.businessName} (${retailerId})`,
        details: `Created new retailer account in ${data.city} with ${data.initialCredits} credits.`,
      });

      return newRetailer;
    } catch (error) {
      console.error('Create Retailer Error:', error);
      throw error;
    }
  },

  // Allocate Credits (Atomic Transaction via Node.js Backend)
  async allocateCredits(retailerId, count, reason = 'Super Admin Allocation', performerName = 'Super Admin') {
    const res = await fetch(`${BACKEND_API}/retailers/credits`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({
        retailerId,
        amount: count,
        performer: performerName,
        reason,
      }),
    });

    const data = await res.json();
    if (!res.ok || !data.success) {
      throw new Error(data.message || 'Failed to allocate credits');
    }
    return data.data;
  },

  // Toggle Retailer Status (Activate / Suspend via Node.js Backend)
  async toggleRetailerStatus(retailerId, newStatus, performerName = 'Super Admin') {
    const res = await fetch(`${BACKEND_API}/retailers/toggle-status`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({
        retailerId,
        status: newStatus,
        performer: performerName,
      }),
    });

    const data = await res.json();
    if (!res.ok || !data.success) {
      throw new Error(data.message || 'Failed to update retailer status');
    }
    return data.data?.status || newStatus;
  },

  // Delete Retailer
  async deleteRetailer(retailerId, performerName = 'Super Admin') {
    try {
      try {
        await fetch(`${BACKEND_API}/retailers/${encodeURIComponent(retailerId)}`, {
          method: 'DELETE',
          headers: { 'Content-Type': 'application/json' },
          body: JSON.stringify({ performerName }),
        });
      } catch (_) {}

      return true;
    } catch (error) {
      console.error('Delete Retailer Error:', error);
      throw error;
    }
  },
};
